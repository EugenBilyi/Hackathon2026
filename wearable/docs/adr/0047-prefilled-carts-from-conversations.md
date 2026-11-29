# ADR 0047: Prefilled shopping carts from products named in conversations

- Status: accepted for the demo
- Scope: enrichment prompt v3 (`products`), `wearable_backend/commerce` (store registry, catalog snapshots, matching, cart links), job result `orders`, phone cart card, perfume-consultant demo memory
- Builds on: ADR 0044 (automatic enrichment), ADR 0046 (suggested actions)

## Context

People order what they talk about: a perfume consultant promises a client a travel spray, a technician notes the parts to buy, a voice note lists coffee and a phone case. Finding each product on a site and filling a cart is repetitive work. Many shops accept a link that opens a prefilled cart:

- Shopify: cart permalinks `/cart/{variant_id}:{qty},...` (open checkout); a newer `/buy/` form exists. Checked on zoologistperfumes.com: the link opened checkout with 2 × Toucan Sample and 1 × Bee Travel Spray.
- Amazon: the Add to Cart form `/gp/aws/cart/add.html?ASIN.1=..&Quantity.1=..` on every regional domain; without a session Amazon asks to sign in and then adds the items.
- WooCommerce adds one product per link natively (several with a plugin); BigCommerce one SKU per link; Instacart only through its API. These are not connected.

Shopify's public `products.json` gives a catalog, but stores rate-limit and then block automated clients (429 `local_rate_limited`, 403) after a few requests from one address, which happened on the hackathon network.

## Decision

- **The model names, the server decides.** Enrichment v3 adds `products`: name normalized to how shops sell it (nicknames and other languages translated, e.g. "тукан" → "Toucan", "тефлоновая лента" → "PTFE thread seal tape"), variant, quantity, optional store id from the list in the prompt, intent `order` or `interest`, segment time. A pack size is a variant, not a quantity (a number above 99 is moved to the variant).
- **Catalog snapshots in the repository** (`commerce/catalogs/*.json`) and a registry (`commerce/stores.json`: id, name, platform, https base URL, currency, topics). No network at runtime. `wearable-catalog <store>` refreshes Shopify snapshots slowly and stops on the first refusal. Connected now: Zoologist Perfumes (100 variants from the team's snapshot), Amazon.de (13 curated ASINs: plumbing and heating supplies, workwear, perfume-shop supplies), Death Wish Coffee, Allbirds, Mous (from their `products.json`, 10-14 each).
- **Deterministic matching**: word coverage, word order and spelling against catalog titles (Amazon titles carry an English description in parentheses); the spoken variant breaks ties between forms; a spoken number missing from a title is penalized; a brand name equal to the store name is ignored. Below the threshold nothing is linked; the name is listed as "not in any connected store". Close forms (sample / travel spray / deluxe bottle) are returned as alternatives.
- **Carts per store** in the stored job result (`orders`): items with catalog price and quantity (1-20), `selected` true only for items someone decided to buy (when only `interest` items exist, as in a consultation, all are selected), total, catalog date, the link. Cart links accept only references from that store's catalog.
- **The phone never buys.** The cart card lets the user tick items, change quantities and forms, and then opens the shop's own cart or checkout (`ACTION_VIEW`) or shares the link (for example with the client). Payment, address and account stay on the shop's site. Prices are labelled as catalog prices of a date.
- `WEARABLE_STORES` = `all` (default) | `off` | comma list of store ids.

## Consequences

- One Shopify connector covers many shops; adding one is a registry entry plus a snapshot. Amazon needs curated ASINs because it has no public catalog.
- Snapshots age: prices and availability on the site may differ; the card says so.
- Matching is lexical after the model's normalization. It is predictable and testable offline; very large catalogs would need embedding pre-selection (bge-m3 is available) before the same rules.
- Product mentions and carts leave the server only as a link the user opens; no shop account or API key is involved.

## Verification

- Backend tests (`tests/test_commerce.py`): registry and references, Shopify and Amazon links, refusal of foreign references, matching by name, variant and number, alternatives, brand prefix, plurals, pack sizes, grouping, selection, merging and clamping, `WEARABLE_STORES`, stored result.
- Phone test: order parsing, rejection of non-https stores, links after edits for both platforms.
- PERUN on a Russian perfume-shop dialogue: Toucan travel spray, 2 × Bee sample (order), Elephant (interest, not selected), Amazon test strips and atomizers; the Zoologist link opened checkout with the right items.
- Demo memory `memory/seeds/perfume-consultant.json`: 16 recordings, 50 product mentions, carts in four stores, one brand-only mention unmatched.
