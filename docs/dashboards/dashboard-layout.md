---
title: Dashboard layout
summary: Organize cards into tabs and sections, move, resize, and duplicate cards, and set the dashboard's width.
---

# Dashboard layout

To keep a dashboard easy to read, you can split its cards into tabs, arrange the cards on the grid, and change the width of the dashboard.

## Dashboard tabs

You can add multiple tabs to a dashboard to keep your cards organized.

![Dashboard tabs](https://cdn.metabase.com/docs/0ddb85f8818b62ab5692754829bb3dcba22704756f173edd832e657ba23ca2e8/dashboard-tabs.png)

### Duplicate a tab

When in dashboard edit mode, you can duplicate a tab and all its cards by clicking on the down arrow next to the tab that you want to copy.

### Moving cards between tabs

See [Arranging cards](#arranging-dashboard-cards).

## Arranging dashboard cards

To edit dashboard cards and move them around, click the **pencil** icon in the top right of a dashboard to enter the dashboard's editing interface.

### Moving cards around

Once you're in edit mode, you'll see a grid appear. You can move and resize the cards in the dashboard to your liking and they'll snap to the grid.

![Editing dashboard](https://cdn.metabase.com/docs/01ed7701f7b3a17d411737dd832c41ed7fe8e9bc62a9663919f2a43cf770440e/duplicate-card.png)

- **Duplicate a card**: hover over the card and click the Duplicate icon.
- **Move a card to a new tab**: hover over the card, click the move icon, and select the tab you want to move the card to.
- **Move a card within a tab**: click and drag the card. Other cards will move out of the way.
- **Resize a card**: click the handle at the bottom right corner of the card, and drag to resize. Nearby cards will move away to accommodate the new size.
- **Remove a card**: hover over the card and click the X icon in the top right corner.
- **Replace a card**: hover over the card and click the Replace icon in the top right corner. Search for a question to swap in for the existing question on that card. You can only replace a question with another question, not another type of card (like a text card).

Metabase will automatically update a question's display to make sure your data looks great at any size you choose.

To edit the cards themselves, see [Editing dashboard cards](./dashboard-cards.md#editing-dashboard-cards).

### Dashboard sections

To speed up card arrangement, you can add **sections** to your dashboards.

![Add section](https://cdn.metabase.com/docs/c9441f5a78c16b9d121d99140303d395b0e93314ed55baa4941bf670fb400668/add-section.png)

Sections are templates with headings and pre-arranged cards. Once you add a section to a dashboard, you can pick questions for each card, and make any other changes you like. You can only pick questions for cards, not another type of card (like a text card).

If you forget to set a question for a card, the dashboard will simply render a blank card.

Sections include:

**KPI Grid**

![KPI Grid](https://cdn.metabase.com/docs/99e3af5a3d3a4322384a3a37f029eb5b455135a4ef965e8922904f26a2951c7a/kpi-grid.png)

**Large chart with KPIs to the right**

![Large chart with KPIS to the right**](https://cdn.metabase.com/docs/8b282025de8e0c12e766332b9297dec5fa6c3dc6c82403fa93518f023bf5c62d/large-chart-with-kpis-to-the-right.png)

**KPIs with large chart below**

![KPIs with large chart below](https://cdn.metabase.com/docs/e9cb460d46db1c3adfe9889752fc04d5166f3163c2940427c6e7daed3e4a6559/kpis-with-large-chart-below.png)

## Dashboard width

You can change the width of a dashboard by going into the three dots menu in the upper right:

![Change dashboard width](https://cdn.metabase.com/docs/0c02d0294db1bb385cc00c46e5770c89be0d66c3b45a53ef08c9b6403ae3db12/toggle-width.png)

- **Fixed width** (default). Metabase will restrict the layout to a fixed width in the center of the screen. This fixed width can keep dashboard layouts consistent between smaller laptop screens and larger desktop screens.
- **Full width**. The layout and cards will expand to take up the full width of the screen.
