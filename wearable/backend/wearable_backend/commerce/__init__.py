"""Prefilled shopping carts from spoken product mentions (ADR 0047).

The LLM only names what was said ("two Toucan samples", "PTFE tape") and normalizes
the name to the one shops use. Everything that ends up in a link is decided here,
deterministically: the product must exist in a store's catalog snapshot, prices come
from the catalog, quantities are bounded, and the cart link is built by the store's
platform rule. A link never buys anything; the user reviews and pays on the shop's site.

Supported platforms:
- shopify: `{base}/cart/{variant_id}:{qty},...` (cart permalink, opens checkout);
- amazon:  `{base}/gp/aws/cart/add.html?ASIN.1=..&Quantity.1=..` (Add to Cart form).
"""
from __future__ import annotations

import json
import re
import unicodedata
from dataclasses import dataclass
from difflib import SequenceMatcher
from functools import lru_cache
from importlib.resources import files
from typing import Any
from urllib.parse import quote_plus, urlencode, urlsplit

PLATFORMS = ("shopify", "amazon")
MAX_QUANTITY = 20
MIN_SCORE = 0.55
# A second candidate this close to the best is offered as an alternative.
ALTERNATIVE_MARGIN = 0.08
_REF = {"shopify": re.compile(r"^\d{5,20}$"), "amazon": re.compile(r"^[A-Z0-9]{10}$")}
_TOKEN = re.compile(r"[a-z0-9]+")
_STOP = {"the", "a", "an", "of", "and", "for", "with", "x", "edition", "zoologist", "stuck", "stück", "pcs"}


@dataclass(frozen=True)
class Product:
    ref: str
    title: str
    type: str | None
    price: float | None


@dataclass(frozen=True)
class Store:
    id: str
    name: str
    platform: str
    base_url: str
    currency: str
    topics: tuple[str, ...]
    products: tuple[Product, ...]
    fetched_at: str

    def search_url(self, text: str) -> str:
        """The store's own search for a product name (used when no catalog entry matches)."""
        return f"{self.base_url}{_search_path(self.platform)}{quote_plus(' '.join(text.split())[:100])}"

    def cart_url(self, items: list[tuple[str, int]]) -> str:
        """Cart link for (ref, quantity) pairs; refs must come from this store's catalog."""
        known = {product.ref for product in self.products}
        clean = [(ref, max(1, min(MAX_QUANTITY, int(qty)))) for ref, qty in items if ref in known]
        if not clean:
            raise ValueError("no catalog items")
        if self.platform == "shopify":
            return f"{self.base_url}/cart/" + ",".join(f"{ref}:{qty}" for ref, qty in clean)
        params: dict[str, Any] = {}
        for index, (ref, qty) in enumerate(clean, start=1):
            params[f"ASIN.{index}"] = ref
            params[f"Quantity.{index}"] = qty
        return f"{self.base_url}/gp/aws/cart/add.html?{urlencode(params)}"


def _search_path(platform: str) -> str:
    return "/s?k=" if platform == "amazon" else "/search?q="


def _load_store(entry: dict[str, Any]) -> Store:
    platform = entry["platform"]
    if platform not in PLATFORMS:
        raise ValueError(f"unknown platform {platform}")
    base = entry["base_url"].rstrip("/")
    parts = urlsplit(base)
    if parts.scheme != "https" or not parts.hostname or parts.path or parts.query:
        raise ValueError(f"store {entry['id']} needs a bare https base URL")
    catalog = json.loads(files("wearable_backend.commerce").joinpath(f"catalogs/{entry['id']}.json").read_text("utf-8"))
    products = []
    for item in catalog["products"]:
        ref = str(item["ref"])
        if not _REF[platform].fullmatch(ref):
            raise ValueError(f"invalid {platform} product reference in {entry['id']}: {ref}")
        products.append(Product(ref, item["title"], item.get("type"), item.get("price")))
    return Store(entry["id"], entry["name"], platform, base, entry.get("currency", "USD"), tuple(entry.get("topics", ())),
                 tuple(products), catalog.get("fetched_at", ""))


@lru_cache(maxsize=1)
def stores() -> tuple[Store, ...]:
    registry = json.loads(files("wearable_backend.commerce").joinpath("stores.json").read_text("utf-8"))
    return tuple(_load_store(entry) for entry in registry["stores"])


def store_lines(available: tuple[Store, ...] | None = None) -> list[str]:
    """Short store list for the enrichment prompt: the model may hint which store sells a mention."""
    return [f"{store.id}: {store.name} ({', '.join(store.topics)})" for store in (available or stores())]


# ---------------------------------------------------------------- matching


# Words the model translates one way and shops write another ("пампкин чай" -> "Pumpkin tea", sold as "Pumpkin Chai").
_SYNONYMS = {"tea": "chai", "capsules": "pods", "capsule": "pods", "pod": "pods", "blotters": "blotter",
             "strips": "strip", "atomiser": "atomizer", "atomisers": "atomizer", "atomizers": "atomizer",
             "bottles": "bottle", "samples": "sample", "sprays": "spray", "sneakers": "shoes", "trainers": "shoes"}


def _tokens(text: str) -> list[str]:
    plain = unicodedata.normalize("NFKD", text.lower())
    plain = "".join(char for char in plain if not unicodedata.combining(char))
    return [_SYNONYMS.get(token, token) for token in _TOKEN.findall(plain) if token not in _STOP]


def score(query: str, title: str) -> float:
    """How well a spoken product name matches a catalog title: covered words, then spelling."""
    wanted, have = _tokens(query), _tokens(title)
    if not wanted or not have:
        return 0.0
    have_set = set(have)
    covered = sum(1 for token in wanted if token in have_set or any(
        len(token) >= 3 and (other.startswith(token) or token.startswith(other)) for other in have_set))
    coverage = covered / len(wanted)
    # Extra words in the title (other editions, sizes) lower the score a little, so the closest title wins.
    precision = covered / len(have_set)
    spelling = SequenceMatcher(None, " ".join(wanted), " ".join(have)).ratio()
    return round(0.65 * coverage + 0.15 * precision + 0.20 * spelling, 4)


@dataclass(frozen=True)
class Match:
    store: Store
    product: Product
    score: float
    alternatives: tuple[Product, ...]


def mention_score(name: str, variant: str | None, title: str) -> float:
    """The product name decides; a spoken variant (sample, pods, size 10) breaks ties between its forms."""
    base = score(name, title)
    wanted = _tokens(variant or "")
    have_numbers = {token for token in _tokens(title) if token.isdigit()}
    numbers = {token for token in _tokens(f"{name} {variant or ''}") if token.isdigit()}
    # "a pack of 600" must not become the pack of 400: a spoken number the title lacks costs a lot.
    penalty = 0.8 if numbers and have_numbers and not numbers & have_numbers else 1.0
    if not wanted:
        return round(base * penalty, 4)
    have = set(_tokens(title))
    covered = sum(1 for token in wanted if token in have or any(
        len(token) >= 3 and (other.startswith(token) or token.startswith(other)) for other in have))
    return round((0.75 * base + 0.25 * covered / len(wanted)) * penalty, 4)


def _without_store(name: str, store: Store) -> str:
    """"Death Wish Coffee Pumpkin Chai" is "Pumpkin Chai" in that store: catalog titles omit the brand."""
    brand = set(_tokens(store.name))
    kept = [word for word in name.split() if not set(_tokens(word)) <= brand or not _tokens(word)]
    return " ".join(kept) if kept else name


def match(name: str, variant: str | None, store_hint: str | None, available: tuple[Store, ...] | None = None) -> Match | None:
    """Best catalog product for a mention, in the hinted store when it has a good match, else in any store."""
    candidates = available or stores()
    hinted = [store for store in candidates if store.id == store_hint]
    for pool in ([hinted] if hinted else []) + [list(candidates)]:
        ranked = sorted(((mention_score(_without_store(name, store), variant, product.title), store, product)
                         for store in pool for product in store.products),
                        key=lambda row: row[0], reverse=True)
        if ranked and ranked[0][0] >= MIN_SCORE:
            best, store, product = ranked[0]
            alternatives = tuple(p for s, st, p in ranked[1:6] if st is store and best - s <= ALTERNATIVE_MARGIN)
            return Match(store, product, best, alternatives)
    return None


def orders_for(mentions: list[Any], available: tuple[Store, ...] | None = None) -> list[dict[str, Any]]:
    """Groups matched mentions into one cart per store; unmatched mentions are listed, never linked."""
    groups: dict[str, dict[str, Any]] = {}
    unmatched: list[str] = []
    for mention in mentions:
        found = match(mention.name, mention.variant, mention.store, available)
        if found is None:
            unmatched.append(mention.name)
            continue
        store = found.store
        group = groups.setdefault(store.id, {
            "store_id": store.id, "store_name": store.name, "platform": store.platform, "base_url": store.base_url,
            "currency": store.currency, "catalog_date": store.fetched_at, "intent": "interest", "items": [],
        })
        if mention.intent == "order":
            group["intent"] = "order"
        quantity = max(1, min(MAX_QUANTITY, mention.quantity or 1))
        existing = next((item for item in group["items"] if item["ref"] == found.product.ref), None)
        if existing:
            existing["quantity"] = min(MAX_QUANTITY, existing["quantity"] + quantity)
            continue
        group["items"].append({
            "ref": found.product.ref, "title": found.product.title, "type": found.product.type,
            "price": found.product.price, "quantity": quantity, "spoken": mention.name,
            "start_ms": mention.start_ms, "intent": mention.intent, "score": found.score,
            # Only what someone decided to buy goes into the cart by default; discussed items can be added.
            "selected": mention.intent == "order",
            "alternatives": [{"ref": p.ref, "title": p.title, "price": p.price} for p in found.alternatives],
        })
    result = []
    for group in groups.values():
        store = next(s for s in (available or stores()) if s.id == group["store_id"])
        chosen = [item for item in group["items"] if item["selected"]]
        if not chosen:
            # Only discussed products (a consultation): offer all of them, e.g. to send to the customer.
            for item in group["items"]:
                item["selected"] = True
            chosen = group["items"]
        group["cart_url"] = store.cart_url([(item["ref"], item["quantity"]) for item in chosen])
        prices = [item["price"] for item in chosen]
        group["total"] = round(sum(p * i["quantity"] for p, i in zip(prices, chosen)), 2) if None not in prices else None
        result.append(group)
    if unmatched:
        entry: dict[str, Any] = {"store_id": None, "unmatched": unmatched}
        search = next((s for s in (available or stores()) if s.platform == "amazon"), None)
        if search is not None:
            # Not in a catalog snapshot is not "not sold anywhere": a ready search saves typing it again.
            entry["search"] = [{"name": name, "store_name": search.name, "url": search.search_url(name)} for name in unmatched]
        result.append(entry)
    return result
