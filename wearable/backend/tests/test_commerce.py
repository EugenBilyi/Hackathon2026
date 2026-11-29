"""Prefilled carts from product mentions (ADR 0047)."""
from __future__ import annotations

import json
from urllib.parse import parse_qs, urlsplit

import pytest

from wearable_backend import commerce, enrichment
from wearable_backend.llm.models import Enrichment, ProductMention


def mention(name, variant=None, quantity=None, store=None, intent="order", start_ms=None) -> ProductMention:
    return ProductMention(name=name, variant=variant, quantity=quantity, store=store, intent=intent, start_ms=start_ms)


def store(store_id: str) -> commerce.Store:
    return next(s for s in commerce.stores() if s.id == store_id)


def test_registry_loads_every_store_with_valid_references() -> None:
    loaded = {s.id: s for s in commerce.stores()}
    assert {"zoologist", "amazon_de", "deathwish", "allbirds", "mous"} <= set(loaded)
    assert len(loaded["zoologist"].products) == 100
    assert all(s.base_url.startswith("https://") for s in loaded.values())


def test_shopify_and_amazon_cart_links() -> None:
    assert store("zoologist").cart_url([("43871565348923", 2), ("31110017122363", 1)]) == \
        "https://www.zoologistperfumes.com/cart/43871565348923:2,31110017122363:1"
    query = parse_qs(urlsplit(store("amazon_de").cart_url([("B071X6PC89", 3), ("B07Y21GMKQ", 99)])).query)
    assert query == {"ASIN.1": ["B071X6PC89"], "Quantity.1": ["3"], "ASIN.2": ["B07Y21GMKQ"],
                     "Quantity.2": [str(commerce.MAX_QUANTITY)]}


def test_cart_link_refuses_references_outside_the_catalog() -> None:
    with pytest.raises(ValueError):
        store("zoologist").cart_url([("123456789", 1)])
    # A reference from another store is not this store's product either.
    with pytest.raises(ValueError):
        store("amazon_de").cart_url([("43871565348923", 1)])


@pytest.mark.parametrize(("name", "variant", "hint", "expected"), [
    ("Toucan", "sample", None, "Toucan Sample"),
    ("Bee", "travel spray", "zoologist", "Bee Travel Spray"),
    ("Pumpkin Chai coffee", "pods", None, "Pumpkin Chai Single-Serve Pods — 10 count"),
    ("perfume blotters", "pack of 600", "amazon_de", "600 Stück Parfüm Teststreifen"),
    ("PTFE thread seal tape", None, None, "VCE PTFE Teflonband"),
])
def test_matching_uses_name_variant_and_numbers(name, variant, hint, expected) -> None:
    found = commerce.match(name, variant, hint)
    assert found is not None and found.product.title.startswith(expected)


def test_a_name_without_variant_offers_the_other_forms_and_nonsense_matches_nothing() -> None:
    found = commerce.match("Toucan", None, None)
    assert found.product.title == "Toucan Sample"
    assert {p.title for p in found.alternatives} == {"Toucan Travel Spray", "Toucan Deluxe Bottle"}
    assert commerce.match("Grundfos Magna3 circulation pump", None, None) is None


def test_orders_group_by_store_select_only_ordered_items_and_merge_repeats() -> None:
    orders = commerce.orders_for([
        mention("Toucan", "travel spray"),
        mention("Bee", "sample", quantity=2),
        mention("Bee", "sample"),
        mention("Elephant", intent="interest"),
        mention("perfume atomizer", quantity=99, store="amazon_de"),
        mention("Unobtainium"),
    ])
    zoologist = next(o for o in orders if o.get("store_id") == "zoologist")
    by_title = {item["title"]: item for item in zoologist["items"]}
    assert by_title["Bee Sample"]["quantity"] == 3
    assert not next(i for t, i in by_title.items() if t.startswith("Elephant"))["selected"]
    assert zoologist["cart_url"] == "https://www.zoologistperfumes.com/cart/43871571443771:1,31109949915195:3"
    assert zoologist["total"] == 54 + 27 and zoologist["intent"] == "order"
    amazon = next(o for o in orders if o.get("store_id") == "amazon_de")
    assert amazon["items"][0]["quantity"] == commerce.MAX_QUANTITY
    assert orders[-1]["unmatched"] == ["Unobtainium"]
    assert orders[-1]["search"] == [{"name": "Unobtainium", "store_name": "Amazon.de",
                                     "url": "https://www.amazon.de/s?k=Unobtainium"}]
    assert store("zoologist").search_url("Toucan  sample") == "https://www.zoologistperfumes.com/search?q=Toucan+sample"


def test_a_consultation_with_only_discussed_products_offers_all_of_them() -> None:
    orders = commerce.orders_for([mention("Squid", "sample", intent="interest"), mention("Lovebird", "sample", intent="interest")])
    assert orders[0]["intent"] == "interest" and all(item["selected"] for item in orders[0]["items"])
    assert orders[0]["cart_url"].count(":1") == 2


def test_store_selection_from_environment() -> None:
    assert enrichment.shop_stores({}) == commerce.stores()
    assert enrichment.shop_stores({"WEARABLE_STORES": "off"}) == ()
    assert [s.id for s in enrichment.shop_stores({"WEARABLE_STORES": "amazon_de, zoologist"})] == ["zoologist", "amazon_de"]
    with pytest.raises(ValueError):
        enrichment.shop_stores({"WEARABLE_STORES": "ebay"})


def test_stored_enrichment_carries_orders_and_drops_bad_mentions() -> None:
    result = Enrichment.model_validate({
        "summary": "s", "action_items": [], "topics": [], "suggested_actions": [],
        "products": [
            {"name": "Toucan", "variant": "sample", "quantity": 2, "store": None, "intent": "order", "start_ms": 0},
            {"name": "", "variant": None, "quantity": 1, "store": None, "intent": "order", "start_ms": None},
            {"name": "Bee", "variant": None, "quantity": 0, "store": None, "intent": "buy", "start_ms": None},
        ],
    })
    assert [p.name for p in result.products] == ["Toucan"]
    stored = json.loads(enrichment.stored_json(result, commerce.stores()))
    assert stored["orders"][0]["cart_url"].endswith("/cart/43871565348923:2")
    assert json.loads(enrichment.stored_json(result))["orders"] == []
    request = enrichment.request_for(type("T", (), {"language": "ru", "segments": (), "text": "x", "gaps_ms": ()})(),
                                     None, commerce.stores())
    assert request.stores[0].startswith("zoologist: Zoologist Perfumes")


def test_brand_names_plurals_and_pack_sizes_from_real_recordings() -> None:
    assert commerce.match("Death Wish Coffee Pumpkin Chai", "pods", None).product.title.startswith("Pumpkin Chai Single-Serve Pods")
    assert commerce.match("gift bag", None, None).store.id == "amazon_de"
    pack = mention("perfume test strips", quantity=600)
    assert (pack.quantity, pack.variant) == (None, "600")
    assert commerce.match(pack.name, pack.variant, None).product.title.startswith("600 Stück")


def test_synonyms_bridge_translation_and_shop_wording() -> None:
    assert commerce.match("Pumpkin tea", "capsules", None).product.title.startswith("Pumpkin Chai Single-Serve Pods")
