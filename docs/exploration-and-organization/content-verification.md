---
title: Content verification
summary: Mark items as verified to show they're accurate and up to date. Verified items get a checkmark and rank higher in search.
---

# Content verification

{% include plans-blockquote.html feature="Content verification" %}

![Verified icon](https://cdn.metabase.com/docs/33d829c91143d02eaa9d21a04fdb4f55776e24fa353d5b9a2ba5123d411f54c0/verified-icon.png?w=2576&h=688)

Admins can verify items to let others know that the content is accurate and up to date.

If you use [Git integration](../data-modeling/semantic-layer/git-integration.md) with **Mark synced content as official** turned on, content verification is hidden. See [Marking synced content as official](../data-modeling/semantic-layer/git-integration.md#marking-synced-content-as-official).

## Benefits of verifying an item

- Verified items get a fancy blue checkmark next to them.
- They show up higher in search suggestions and results.
- The models and metrics browsers allow you to filter for verified items.

![Verified models toggle](https://cdn.metabase.com/docs/3ef14a3f2e4113fc9e979a16f26910947dc35d4922e317af561671935cc47c2b/verified-only.png?w=1099&h=240)

## Verifying items

To verify an item, an admin can click on the three-dot menu (**...**) in the upper right when viewing that item and select: **Verify this item**.

![Verify this dashboard](https://cdn.metabase.com/docs/2b80952197a049adde4c9825a9513378d43afeac34376be6e37db423500e7f3b/verify-this-dashboard.png?w=1127&h=393)

## Removing verification status

To remove verification from an item, admins can:

1. Visit the item.
2. Click on the three-dot menu (**...**).
3. Select **remove verification**.

## Changes to queries require re-verification

If anyone makes any changes to a question, metric, or model's _query_, Metabase will remove the verification status (the check mark will disappear). The logic here is that changing the results in any way should require re-verification.

Dashboard verification works a little differently (since there's no underlying query). Dashboard verification is sticky; you can modify a verified dashboard and it'll retain its verified status.

## Verifiable items

Admins can verify the following items:

- [Questions](../questions/start.md)
- [Models](../data-modeling/models/models.md)
- [Metrics](../data-modeling/semantic-layer/metrics.md)
- [Dashboards](../dashboards/introduction.md)

Dashboard verification status has no effect on its questions. Questions must be verified independently.

## Further reading

- [Official collections](./collections.md#official-collections)
- [Library](../data-modeling/semantic-layer/library.md)
