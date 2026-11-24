# Retail store migration adapter (design, 2026-11-23)

Status: **design, nothing built.** Owner asked (2026-11-23) how to move a local beauty / light-goods
store from its current POS onto GS-SSP (Iris / Ourea + Cael). This adapter is the one way any retail
store's data comes in: a beauty shop on Square today, a grocery on a local SQL Server tomorrow.

## 1. What it does

```mermaid
flowchart LR
  subgraph Sources
    A1[Square API]:::s
    A2[Shopify CSV / API]:::s
    A3[Lightspeed / Clover CSV]:::s
    A4[Generic CSV / Excel]:::s
    A5[SQL database backup]:::s
  end
  A1 & A2 & A3 & A4 & A5 --> C[Connector<br/>extract]
  C --> M[Canonical model<br/>one shape for every source]
  M --> V[Validate + clean<br/>issues report]
  V --> P[Plan<br/>insert / update / skip per record]
  P -->|dry run: report only| R[Reconciliation report]
  P -->|owner approves| L[Loader<br/>idempotent, batched]
  L --> G[(GS-SSP<br/>products, retail, member, giftcard)]
  G --> R
  classDef s fill:#eef,stroke:#88a
```

Three modes, same pipeline:

| Mode | When | What changes |
|---|---|---|
| **One-shot** | Trial imports, and the cutover night | Everything, from a fresh export |
| **Delta** | Cutover night after a trial import days earlier | Only records changed since the last run (prices, stock, new members, balances) |
| **Sync** (later, only if the old system must stay) | Store keeps a head-office ERP | Scheduled pull of catalog / prices; our sales pushed back. Not in phase 1 |

## 2. Where it runs

- **Cael** page *Organizations → store → Migrate* (sys admin + the store owner): pick the source, upload
  files or enter API credentials, set the mapping, run a dry run, read the report, approve, load.
- **Edge Function `migrate-run`**: extract + validate + plan + load. Large files are uploaded to the
  private bucket `migrate` first; the function streams them. API tokens (Square, Shopify) are stored
  with the job in Supabase Vault, never in the browser, deleted when the job is closed.
- **Schema `migrate`** (database_design.md §3: one schema per domain, reached only through
  `public.migrate_*` RPCs, sys admin / store owner only):

| Table | Holds |
|---|---|
| `migrate.jobs` | One migration: org, source, mode, mapping (JSONB), status (`draft → planned → loading → loaded → closed`), counts, who approved, totals signed off |
| `migrate.staging` | Canonical records of a run (entity, external_id, payload JSONB, plan action, issues) -- the dry run lives here, nothing touches live tables |
| `migrate.external_ids` | `(org_id, source, entity, external_id) → our id`: makes every load idempotent and lets a delta run update instead of duplicate |
| `migrate.issues` | Per-record problems (severity, rule, message, suggested fix), shown in Cael and exportable as CSV for the store to fix |

## 3. Canonical model

Every connector emits these and nothing else; everything after the connector is source-blind.

```ts
type Money = number;                       // cents, CAD

interface CProduct {
  externalId: string;                      // the source's id (Square catalog object id, Shopify variant id, row number…)
  groupExternalId?: string;                // the style it belongs to (lipstick "Rouge 24h") when the source has variants
  brand?: string; name: string; variantLabel?: string;   // "Rouge 24h" + "#212 Coral"
  nameI18n?: Record<string, string>;
  barcodes: string[];                      // first = primary; all UPC/EAN/store codes
  sku?: string;
  priceCents: Money; costCents?: Money; compareAtCents?: Money;
  taxCode: 'HST' | 'EXEMPT' | string;      // mapped to tax_rate_bps by the job's mapping
  category?: string;                       // source's own; mapped to our categories
  active: boolean;
  imageUrl?: string;
}
interface CStock    { productExternalId: string; location?: string; qty: number; lots?: { lot?: string; expires?: string; qty: number }[] }
interface CCustomer { externalId: string; phone?: string; email?: string; name?: string; birthday?: string; joinedAt?: string; notes?: string }
interface CPoints   { customerExternalId: string; balance: number; lifetime?: number; asOf: string }
interface CGiftCard { externalId: string; code: string; balanceCents: Money; issuedAt?: string; expiresAt?: string; customerExternalId?: string }
interface CSale     { externalId: string; at: string; totalCents: Money; taxCents: Money; method: string;
                      lines: { productExternalId?: string; name: string; qty: number; unitCents: Money; taxCode: string }[];
                      customerExternalId?: string }   // history, read-only on our side
interface CSupplier { externalId: string; name: string; contact?: string }
```

## 4. Connectors

One interface; each source is a small file.

```ts
interface SourceConnector {
  id: 'square' | 'shopify' | 'lightspeed' | 'clover' | 'csv' | 'sql';
  /** What this connector needs: files (with expected names / sheets) or credentials. */
  inputs(): ConnectorInput[];
  /** Quick look before running: does the file / account look like this source? counts per entity. */
  probe(input: ConnectorInputValues): Promise<{ ok: boolean; counts: Partial<Record<Entity, number>>; warnings: string[] }>;
  /** Streams canonical records; `since` = delta mode. */
  extract(input: ConnectorInputValues, since?: string): AsyncIterable<CanonicalRecord>;
}
```

| Connector | Input | Notes |
|---|---|---|
| `square` | OAuth token (read-only scopes: ITEMS, CUSTOMERS, INVENTORY, GIFTCARDS, ORDERS) | Items/variations → CProduct with group; Loyalty API for points; paginated, delta by `updated_at` |
| `shopify` | Products CSV + Customers CSV, or Admin API token | Variants native (option1/2/3 → variantLabel); gift cards only via API on Plus |
| `lightspeed`, `clover` | Their CSV exports | Column maps; stock from inventory report |
| `csv` | Our template (or any sheet + a column map saved in the job) | The fallback for anything, incl. Excel bookkeeping; reuses Cael's existing `planImport` column matching (name / 名称, barcode / 条码…) |
| `sql` | A database backup (SQL Server .bak, Access .mdb, MySQL dump) restored on our side, + a mapping of their tables | For local POS software. Run by us, not self-service |

## 5. Validate and clean

Rules run on staging; each issue has a severity. **Blocking** issues stop the load until fixed or
explicitly skipped; **warnings** are listed for the store to confirm.

| Rule | Severity | Fix offered |
|---|---|---|
| Barcode on two products | Blocking | Keep on one, the other gets a store code |
| Barcode malformed (bad UPC/EAN check digit, spaces, scientific notation from Excel) | Warning | Normalise; flag if the check digit fails |
| No barcode | Warning | Generate a store code (`2xxxxxxxxxxxx`, EAN in-store range) + print labels |
| No price / price 0 | Blocking | — |
| Price below cost | Warning | — |
| Unknown tax code | Blocking | Map in the job's tax mapping |
| Negative stock | Warning | Set to 0 or count on the night |
| Inactive product with stock | Warning | Import inactive or skip |
| Same phone on two customers | Warning | Merge (points added, earliest join date) |
| Phone unusable | Warning | Keep by email / name, no phone lookup at the till |
| Gift card code duplicate / balance < 0 | Blocking | — |
| Variant without a group / group with one variant | Info | Flatten |

## 6. Mapping to GS-SSP

| Canonical | GS-SSP | Today | Needs |
|---|---|---|---|
| CProduct | `public.products` (vertical RETAIL), `attributes` {category, tax_rate_bps, stock_qty} | Yes | `attributes.cost_cents`, `attributes.group_id` + `variant_label`, `attributes.brand` |
| barcodes[1..] | — | One `barcode` column | `retail.product_barcodes (org_id, barcode unique per org, product_id)`; Iris / Ourea scan lookup checks it too |
| CStock | `attributes.stock_qty` + a `retail.stock_moves` row reason `import` | Yes (moves exist) | reason `import` |
| lots / expiry | — | No | Phase 2: `retail.stock_lots`; 小海狸 alert `expiring_soon` |
| CCustomer | `member.members` (by phone) | Yes | `cmp_member_import` RPC (batch, dedupe by phone) |
| CPoints | `member.points_ledger` opening entry, reason `migrated` | Ledger exists | Reason `migrated`, one row per member, balance = opening |
| CGiftCard | — | No | New schema `giftcard` (cards, ledger; issue / redeem / refund on Iris and Ourea) -- needed before cutover if the store has cards out |
| CSale | — | No | `retail.history_sales` + lines, read-only: lookups for returns, year-on-year reports; never counted in today's day report or loyalty |
| CSupplier | — | No | Phase 2 with purchase orders |

## 7. Loader

- **Idempotent**: every write goes through `migrate.external_ids`; a rerun updates the same rows. Our
  products already unique per `(org_id, barcode)` -- a barcode match with no external id links it.
- **Batched** (500 rows per RPC), in order: categories → products → barcodes → stock → members →
  points → gift cards → history. A failed batch stops the job, the report says where; rerun resumes.
- **Never deletes** live data. Products missing from a later export are flagged, not removed.
- **Stock on the night**: either the source's stock or a count sheet (CSV from the counted shelves),
  chosen in the job.

## 8. Reconciliation (the owner signs this)

Printed and kept with the job before the job is closed:

| Check | Source | GS-SSP | Must |
|---|---|---|---|
| Active products | n | n | equal (minus skipped, listed) |
| Units in stock (sum) | n | n | equal |
| Stock value at cost / at retail | $ | $ | equal |
| Members | n | n | equal minus merges (listed) |
| **Points outstanding (sum)** | n | n | **exactly equal** |
| **Gift card balances (sum)** | $ | $ | **exactly equal** |
| Spot checks | 30 products scanned at the till, 10 members' points, 5 gift cards | | all match |

## 9. Cutover runbook (with the adapter)

1. Week 1: probe the source, first dry run, issues CSV to the store.
2. Week 2: store fixes data; second dry run into a **test org** (`测试 · 美妆 · 割接`); staff scan 50 real products on Iris.
3. Week 3: parallel run on the test org; Nuvei account approved.
4. Cutover night: old POS closes the day → final export → **delta** run into the real org → stock count → reconciliation signed → test receipt.
5. Week 4: daily check of sales and stock; old POS kept 30 days for rollback.

## 10. Build order

| Step | What | Size |
|---|---|---|
| 1 | `migrate` schema, jobs / staging / issues / external_ids, `migrate_*` RPCs | 2 d |
| 2 | Canonical model + `csv` connector (reusing Cael's column matching) + validation rules + dry-run report in Cael | 3 d |
| 3 | Loader for products / barcodes / stock / members / points + reconciliation report | 3 d |
| 4 | Product gaps: alternate barcodes (+ scan lookup on Iris / Ourea), cost, brand, variant group | 2 d |
| 5 | `square` connector (most likely source for a small Canadian shop) | 2 d |
| 6 | Gift cards (`giftcard` schema + Iris / Ourea) if the store has cards out | 5 d |
| 7 | `shopify`, `lightspeed`, history sales, `sql` -- when a store needs them | each 1–3 d |

Hardware scanner support on Iris / Ourea (USB / Bluetooth keyboard-wedge) is separate but needed for
any retail cutover.

## 11. Not decided

- Square / Shopify OAuth app registration (ours, once) vs. the store creating a token.
- How long history sales go back (suggest 12 months, for returns and year-on-year).
- Whether variant groups show as one tile with a shade picker on the till (nicer) or flat (phase 1).
