"""`wearable-catalog`: refreshes Shopify catalog snapshots from the stores' public products.json (ADR 0047).

Shopify rate-limits and blocks automated clients quickly (429 `local_rate_limited`,
then 403), so this tool is slow on purpose: one page at a time, a pause between pages,
and it stops on the first refusal instead of retrying in a loop. Snapshots are checked
into the repository, so the server never needs the network for catalogs. Amazon has no
public catalog; its snapshot is curated by hand from search results.

Usage: wearable-catalog zoologist deathwish [--max 200] [--pause 3]
"""
from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.error
import urllib.request
from datetime import date
from pathlib import Path

from wearable_backend.commerce import stores

CATALOGS = Path(__file__).resolve().parent / "catalogs"
USER_AGENT = "Mozilla/5.0 (compatible; wearable-catalog/1.0)"


def fetch_shopify(base_url: str, limit: int, pause: float) -> list[dict]:
    rows: list[dict] = []
    for page in range(1, 11):
        request = urllib.request.Request(f"{base_url}/products.json?limit=250&page={page}", headers={"User-Agent": USER_AGENT})
        try:
            with urllib.request.urlopen(request, timeout=20) as response:  # noqa: S310 - https base URL from the registry
                products = json.loads(response.read())["products"]
        except urllib.error.HTTPError as error:
            raise RuntimeError(f"{base_url} refused page {page}: HTTP {error.code} (try later or from another network)") from error
        if not products:
            break
        for product in products:
            for variant in product["variants"]:
                if not variant.get("available"):
                    continue
                title = product["title"] + ("" if variant["title"] == "Default Title" else f" — {variant['title']}")
                rows.append({"ref": str(variant["id"]), "title": title, "type": product.get("product_type") or None,
                             "price": float(variant["price"])})
                if len(rows) >= limit:
                    return rows
        time.sleep(pause)
    return rows


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="wearable-catalog", description=__doc__.splitlines()[0])
    parser.add_argument("store", nargs="+", help="Store ids from stores.json (Shopify only).")
    parser.add_argument("--max", type=int, default=200, help="Keep at most this many in-stock variants.")
    parser.add_argument("--pause", type=float, default=3.0, help="Seconds between pages.")
    args = parser.parse_args(argv)
    known = {store.id: store for store in stores()}
    for store_id in args.store:
        store = known.get(store_id)
        if store is None or store.platform != "shopify":
            print(f"{store_id}: not a Shopify store in stores.json", file=sys.stderr)
            return 1
        try:
            rows = fetch_shopify(store.base_url, args.max, args.pause)
        except RuntimeError as error:
            print(str(error), file=sys.stderr)
            return 1
        path = CATALOGS / f"{store_id}.json"
        path.write_text(json.dumps({"store": store_id, "fetched_at": date.today().isoformat(),
                                    "source": f"{store.base_url}/products.json", "products": rows},
                                   ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
        print(f"{store_id}: {len(rows)} variant(s) -> {path}")
        time.sleep(args.pause)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
