# Going back behind V41 (scope categories)

| Field | Value |
|---|---|
| Concerns | ADR-0033 amendment 6; migration `V41__scope_categories.sql` |
| Rule | V41 is never reversed, and a scope decision is never rewritten or deleted |

## Is the earlier program safe?

Run this as a database administrator who is not subject to row-level security. It only reads:

```sql
SET row_security = off;
SELECT count(*) FROM psc.scope_decision WHERE category IS NULL;
```

| Result | What to do |
|---|---|
| **0** | The earlier program may run on this database |
| **More than 0** | Do **not** go back. The earlier program cannot create a report for an assessment that has a decision without a category (error 500). Repair the fault in a new version |

Stop the newer program before you count. Otherwise a new decision can arrive after the query.

**Do not leave out the first line.** The platform's own roles (`psc_app`, `psc_owner`) see only one company at a time. Without the line they would count 0 and it would look safe. With it they get an error instead. Where no such administrator exists, set `app.tenant_id` and count for every company.

## What the earlier program does with newer data

| Data | Behaviour |
|---|---|
| Decisions with a category of a pack, such as `core` | Readable in the screen and in reports, shown as the identifier instead of the label |
| New decisions | It offers and stores its five fixed values again. The database accepts them, and the newer program shows them later with their earlier words |
| Interrupted AI runs of the newer version | Cannot be resumed; they end as failed. Start a new run |
| Packs with platform interface 1.1 | Installed versions stay usable. New ones cannot be installed |

## How this was checked

On 2026-12-31 the program of `129ab32` (before A1) ran with V41 added:

- `ReportsTest`, `AssessmentWorkViewsTest`, `AssessmentLifecycleTest` and `CustomerChatTest` passed.
- With a decision of the category `core`, the list (200) and a new report (201) worked.
- With a decision without a category, the list worked (200) and a new report failed (500).

The last two points came from a test written only for this check in a separate copy. In the repository, `ScopeCategoriesTest.theDatabaseNeverLetsACategoryChange` covers the query, the error for the platform's own role and the protection of the values.

"Packs with platform interface 1.1" follows from the code (`PackOperator` compares the interface only when it installs) and was not run.
