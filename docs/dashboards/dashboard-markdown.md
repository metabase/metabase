---
title: Dashboard heading and text cards
summary: Add context to your dashboards with text and heading cards, including formatted text, images, dividers, and filter values.
---

# Dashboard heading and text cards

## Add a heading or text card

To add a heading or text card to a dashboard:

1. Click the **pencil icon** to edit the dashboard.
2. Click the **text card button** in the top right.
3. Choose **Heading** or **Text**.

![Text card menu](https://cdn.metabase.com/docs/61360a54b26b7b5e7d3e6072635da125a231fdb69a27b04e695a6a26a6786a50/text-card-menu.png?w=846&h=442)

To move a card, click and drag it. To resize a card, click and drag the handle in its bottom right corner.

Click a card to edit the text. Click away from the card to preview the text.

## Heading cards

A heading card holds a single line of text. Use a heading card to title a dashboard or label a section of charts.

![Section heading card](https://cdn.metabase.com/docs/11063ecb20cdfd8681001f8f837b9adc0f031461700a0a84b253bb8ecbb76494/section-heading-card.png?w=2112&h=936)

A few things to know about heading cards:

- The text is always left-aligned.
- The text stays the same size, regardless of how you resize the card.
- You can't use Markdown in heading cards. Markdown syntax renders as plain text.

You can add a filter value to a heading card using a variable. See [Add filter values to a card](#add-filter-values-to-a-card).

## Text cards

A text card displays text you write in Markdown. Add formatting like bold text, lists, links, and images.

![Text card Markdown example](https://cdn.metabase.com/docs/e61bfd20757518cfdccdb137b54c3654f631d3984b3fd687f1b9bc995fc140d3/text-card-markdown-example.png?w=2108&h=556)

### Change a text card's alignment

You can set how text sits inside a text card. Open the card's **Visualization options** to choose its alignment:

- **Horizontal alignment:** Left, Center, or Right.
- **Vertical alignment:** Top, Middle, or Bottom.

![Center-aligned text card](https://cdn.metabase.com/docs/25b975711287fbfa872770fb8f9eb80bb42c55e1e293e31d7b80779e4228e54f/text-card-alignment-centered.png?w=1056&h=370)

### Remove a text card's background

By default, a text card has a white background. To remove the background, open the card's **Visualization options** and disable the **Show background** toggle.

Here's the same card with its background on (top) and off (bottom):

![​The same text card shown twice: with its background on (top) and removed (bottom)](https://cdn.metabase.com/docs/2b806a766520ae4596092fc8218693ab7107eb317fadaae02702a8e4e8654718/text-card-background.png?w=706&h=558)

## Add filter values to a card

You can show the value of a dashboard filter inside a heading or text card. This lets you write text that updates when someone changes the filter.

For example, a card might contain:

```text
{% raw %}
Our revenue over {{Date}}:
{% endraw %}
```

Then, when someone selects "Previous 30 days" in the connected filter, the card displays:

![Dashboard card variable](https://cdn.metabase.com/docs/e44c814faf64474d24a599f8f6d848e80d183d652042f6963f41297e2f44ae34/dashboard-card-variable.png?w=880&h=100)

To add a filter value to a card:

1. [Add a filter](../dashboards/filters.md) to your dashboard.
2. Add a variable to your card by wrapping a name in double braces, like `{% raw %}{{Date}}{% endraw %}`.
3. Connect the filter to the card's variable.

## Add an image

You can add an image to a dashboard, as long as your admin hasn't [restricted the domain it's hosted on](../configuring-metabase/domains.md#restrict-where-images-can-load-from). Add a text card and use Markdown image syntax:

```text
![A description of the image](https://example.com/image.png)
```

You can't upload an image to Metabase, only link to images hosted elsewhere.
