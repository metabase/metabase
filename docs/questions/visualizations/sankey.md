---
title: Sankey charts
summary: Show how values flow through multiple steps, with the thickness of each link showing its volume.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/sankey
---

# Sankey charts

Sankey charts show how data flows through multi-dimensional steps. They're useful for showing which elements, called nodes, contribute to the overall flow.

![Left-aligned sankey chart](https://cdn.metabase.com/docs/6f7e613f5f2c9dc5609c5ed7aa8668e340fdecc0b71360aa56264028c5e4c25e/sankey-left-aligned.png)

## Sankey data shape

To create a Sankey chart, you'll need at least three columns in your results:

- **Source column**: specifies a node in the Sankey flow.
- **Target column**: specifies a receiving node.
- **Count column**: value that determines the thickness of the target node.

If you had raw page views where each row had a source page (like the title of a referrer page) and a target page (like the title for the current page view), you could summarize by count and group by the source, then the target.

![Sankey summarize count and group by source and target](https://cdn.metabase.com/docs/3e47656e3f6ace96dbdaad5faaa0540f9084877e65f877cd47f413d62370270d/sankey-summarize-count-source-target.png)

Here's the data shape used to create the chart above.

| Source page  | Target page  | Total Visitors |
| ------------ | ------------ | -------------- |
| Entry        | Homepage     | 584            |
| Homepage     | Product Page | 2,700          |
| Product Page | Add to Cart  | 572            |
| Add to Cart  | Checkout     | 2,490          |
| Checkout     | Purchase     | 1,756          |
| Homepage     | Search       | 2,427          |
| Search       | Product Page | 2,027          |
| Product Page | Add to Cart  | 2,203          |
| Add to Cart  | Checkout     | 1,475          |
| Search       | Product Page | 1,563          |
| Checkout     | Purchase     | 1,041          |
| Homepage     | Exit         | 810            |
| Product Page | Checkout     | 815            |
| Checkout     | Purchase     | 2,217          |
| Homepage     | Exit         | 1,020          |

See [data options](#sankey-data-options).

### Circular dependencies won't work

If some of your sources point to targets that point back to the same sources, Metabase won't be able to create a Sankey chart.

## Sankey data options

To select which columns Metabase should use as the source, target, and values for the Sankey chart, click on the **settings** icon in the bottom right to view the **Data** tab.

![Sankey data options](https://cdn.metabase.com/docs/328072df9005fb6528036f4661af4304eb3e403b5d141bed860d8403f787dcc2/sankey-data-options.png)

Your data can include more than three columns, but each row must include the required three columns: source, target, and a value to scale the size of the target node.

## Sankey display options

You can change a chart's alignment, edge labels, and edge colors.

### Alignment

You can select left, right, or justified alignment for the Sankey chart. Alignment determines how the chart should display the end nodes (a.k.a. leaf nodes or terminal nodes).

The chart in the section above is left-aligned. The end nodes, `Exit` and `Purchase`, are aligned to the left.

For right alignment, the end nodes, `Exit` and `Purchase`, move to the chart's right:

![Right-aligned sankey chart](https://cdn.metabase.com/docs/c0c76bbe96027ae22e6ee2193c95d76a854cd5fb08068641b02ff4d3c4403057/sankey-right-aligned.png)

In this case, justified alignment looks the same, as the end nodes move to take up the whole chart.

### Edge labels

Whether an edge (a.k.a. link or arrow) displays its value. Options for displaying labels include auto, compact, or full formatting.

### Edge color

![Sankey gray edges](https://cdn.metabase.com/docs/58ee1976bd68330ee816642a40c6c9bc55118ff9b48594b5800bdc72f90a2ae1/sankey-gray-edges.png)

Options for edge colors include:

- **Gray**: All edges are gray. Nodes retain their color.
- **Source**: The source node determines the edge colors. The source node is the node to the left of an edge.
- **Target**: The target node determines the edge colors. The target node is the node to the right of an edge.

## Further reading

- [Funnel charts](./funnel.md)
- [Treemaps](./treemap.md)
- [Visualization overview](./visualizing-results.md)
- [Summarizing and grouping](../query-builder/summarizing-and-grouping.md)
