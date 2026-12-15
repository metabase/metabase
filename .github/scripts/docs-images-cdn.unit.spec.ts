import { cdnKey, imageSize, rewriteMarkdown } from "./docs-images-cdn";

describe("rewriteMarkdown", () => {
  const urls = new Map([
    ["docs/questions/images/a.png", "https://cdn.metabase.com/docs/h1/a.png"],
    ["docs/dashboards/images/b.gif", "https://cdn.metabase.com/docs/h2/b.gif"],
  ]);
  const sizes = new Map([
    ["https://cdn.metabase.com/docs/h1/a.png", { width: 1280, height: 720 }],
    ["https://cdn.metabase.com/docs/h2/b.gif", { width: 400, height: 300 }],
  ]);

  it("rewrites ./, ../ and bare paths, keeping titles", () => {
    const { text, used } = rewriteMarkdown(
      [
        "![A](./images/a.png)",
        '![A](images/a.png "Title")',
        "[B](../dashboards/images/b.gif)",
      ].join("\n"),
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect(text).toBe(
      [
        "![A](https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720)",
        '![A](https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720 "Title")',
        "[B](https://cdn.metabase.com/docs/h2/b.gif)",
      ].join("\n"),
    );
    expect([...used].sort()).toEqual([
      "docs/dashboards/images/b.gif",
      "docs/questions/images/a.png",
    ]);
  });

  it("resolves links from the repo root README", () => {
    const { text } = rewriteMarkdown(
      "![A](./docs/questions/images/a.png)",
      "README.md",
      urls,
      sizes,
    );
    expect(text).toBe(
      "![A](https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720)",
    );
  });

  it("matches URL-encoded paths", () => {
    const { text, used } = rewriteMarkdown(
      "![S](./images/my%20shot.png)",
      "docs/questions/page.md",
      new Map([
        [
          "docs/questions/images/my shot.png",
          "https://cdn.metabase.com/docs/h3/my-shot.png",
        ],
      ]),
      new Map([
        [
          "https://cdn.metabase.com/docs/h3/my-shot.png",
          { width: 1280, height: 720 },
        ],
      ]),
    );
    expect(text).toBe(
      "![S](https://cdn.metabase.com/docs/h3/my-shot.png?w=1280&h=720)",
    );
    expect(used.size).toBe(1);
  });

  it("keeps a #fragment or ?query after the CDN URL", () => {
    const { text, used } = rewriteMarkdown(
      [
        "![A](./images/a.png#section)",
        "![A](./images/a.png?raw=true)",
        "![A](./images/a.png?raw=true#gh-dark-mode-only)",
        "[A](./images/a.png#gh-dark-mode-only)",
      ].join("\n"),
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect(text).toBe(
      [
        "![A](https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720#section)",
        "![A](https://cdn.metabase.com/docs/h1/a.png?raw=true&w=1280&h=720)",
        "[![A](https://cdn.metabase.com/docs/h1/a.png?raw=true&w=1280&h=720)](https://cdn.metabase.com/docs/h1/a.png?raw=true#gh-dark-mode-only)",
        "[A](https://cdn.metabase.com/docs/h1/a.png#gh-dark-mode-only)",
      ].join("\n"),
    );
    expect(used.size).toBe(1);
  });

  it("wraps theme-only images in a link so GitHub can hide them", () => {
    const { text } = rewriteMarkdown(
      [
        "![D](./images/a.png#gh-dark-mode-only)",
        "![L](../dashboards/images/b.gif#gh-light-mode-only)",
        '![T](./images/a.png#gh-dark-mode-only "Title")',
      ].join("\n"),
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect(text).toBe(
      [
        "[![D](https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720)](https://cdn.metabase.com/docs/h1/a.png#gh-dark-mode-only)",
        "[![L](https://cdn.metabase.com/docs/h2/b.gif?w=400&h=300)](https://cdn.metabase.com/docs/h2/b.gif#gh-light-mode-only)",
        '[![T](https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720 "Title")](https://cdn.metabase.com/docs/h1/a.png#gh-dark-mode-only)',
      ].join("\n"),
    );
  });

  it("wraps theme-only images whose alt text has brackets", () => {
    const { text } = rewriteMarkdown(
      "![Click [Save]](./images/a.png#gh-dark-mode-only)",
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect(text).toBe(
      "[![Click [Save]](https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720)](https://cdn.metabase.com/docs/h1/a.png#gh-dark-mode-only)",
    );
  });

  it("rewrites reference definitions and HTML images", () => {
    const { text, used, missed } = rewriteMarkdown(
      [
        "![A][a]",
        "[a]: ./images/a.png",
        '   [b]: ../dashboards/images/b.gif#x "Title"',
        '<img src="./images/a.png" width="300">',
        "<img alt='B' src='../dashboards/images/b.gif'>",
      ].join("\n"),
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect(text).toBe(
      [
        "![A][a]",
        "[a]: https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720",
        '   [b]: https://cdn.metabase.com/docs/h2/b.gif?w=400&h=300#x "Title"',
        '<img src="https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720" width="300">',
        "<img alt='B' src='https://cdn.metabase.com/docs/h2/b.gif?w=400&h=300'>",
      ].join("\n"),
    );
    expect(used.size).toBe(2);
    expect(missed.size).toBe(0);
  });

  it("keeps the query and fragment of reference definitions and HTML images", () => {
    const { text } = rewriteMarkdown(
      [
        "[a]: ./images/a.png?raw=true#x",
        '<img src="../dashboards/images/b.gif?raw=true#x">',
      ].join("\n"),
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect(text).toBe(
      [
        "[a]: https://cdn.metabase.com/docs/h1/a.png?raw=true&w=1280&h=720#x",
        '<img src="https://cdn.metabase.com/docs/h2/b.gif?raw=true&w=400&h=300#x">',
      ].join("\n"),
    );
  });

  it("wraps and sizes a dark and light pair", () => {
    const { text, missed } = rewriteMarkdown(
      "![A](./images/a.png#gh-light-mode-only)\n![A](../dashboards/images/b.gif#gh-dark-mode-only)",
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect(text).toBe(
      [
        "[![A](https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720)](https://cdn.metabase.com/docs/h1/a.png#gh-light-mode-only)",
        "[![A](https://cdn.metabase.com/docs/h2/b.gif?w=400&h=300)](https://cdn.metabase.com/docs/h2/b.gif#gh-dark-mode-only)",
      ].join("\n"),
    );
    expect(missed.size).toBe(0);
  });

  it("replaces the size left over from a previous image", () => {
    const { text } = rewriteMarkdown(
      "![A](./images/a.png?w=1&h=2)",
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect(text).toBe(
      "![A](https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720)",
    );
  });

  it("leaves links in code alone", () => {
    const text = [
      "Link it like `![A](./images/a.png)` or ``![A](./images/a.png)``.",
      "```md",
      "![A](./images/a.png)",
      "```",
      "  ~~~",
      "[a]: ./images/a.png",
      "  ~~~",
    ].join("\n");
    const result = rewriteMarkdown(text, "docs/questions/page.md", urls, sizes);
    expect(result.text).toBe(text);
    expect(result.used.size).toBe(0);
    expect(result.missed.size).toBe(0);
  });

  it("reports references it can't rewrite", () => {
    const { missed } = rewriteMarkdown(
      "![A](<./images/a.png>)\n<img src=./images/a.png>",
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect([...missed]).toEqual(["docs/questions/images/a.png"]);
  });

  it.each([
    "![D](./images/a.png#gh-dark-mode-only 'Title')",
    "![D](./images/a.png#gh-dark-mode-only (Title))",
    "![D][d]\n\n[d]: ./images/a.png#gh-dark-mode-only",
    '<img src="./images/a.png#gh-light-mode-only">',
  ])("reports a themed image it can't wrap: %s", (markdown) => {
    const { used, missed } = rewriteMarkdown(
      markdown,
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect([...used]).toEqual(["docs/questions/images/a.png"]);
    expect([...missed]).toEqual(["docs/questions/images/a.png"]);
  });

  it("doesn't wrap an image that's already linked", () => {
    const { text } = rewriteMarkdown(
      "[![D](./images/a.png)](./images/a.png#gh-dark-mode-only)",
      "docs/questions/page.md",
      urls,
      sizes,
    );
    expect(text).toBe(
      "[![D](https://cdn.metabase.com/docs/h1/a.png?w=1280&h=720)](https://cdn.metabase.com/docs/h1/a.png#gh-dark-mode-only)",
    );
  });

  it("leaves external, site-root and unknown links alone", () => {
    const text = [
      "![x](https://example.com/a.png)",
      "![x](https://cdn.metabase.com/docs/h9/other.png)",
      "![x](/questions/images/a.png)",
      "![x](./images/other.png)",
      "[page](./other.md)",
    ].join("\n");
    const result = rewriteMarkdown(text, "docs/questions/page.md", urls, sizes);
    expect(result.text).toBe(text);
    expect(result.used.size).toBe(0);
  });
});

describe("cdnKey", () => {
  it("is the sha256 directory plus a URL-safe basename", () => {
    expect(cdnKey(new TextEncoder().encode("hello"), "docs/x/y z.png")).toBe(
      "docs/2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824/y-z.png",
    );
  });
});

describe("imageSize", () => {
  it("reads PNG and GIF headers", () => {
    const png = Buffer.alloc(24);
    png.write("\x89PNG\r\n\x1a\n", "latin1");
    png.writeUInt32BE(1280, 16);
    png.writeUInt32BE(720, 20);
    expect(imageSize(png)).toEqual({ width: 1280, height: 720 });

    const gif = Buffer.alloc(10);
    gif.write("GIF89a", "latin1");
    gif.writeUInt16LE(400, 6);
    gif.writeUInt16LE(300, 8);
    expect(imageSize(gif)).toEqual({ width: 400, height: 300 });
  });

  it("rejects anything else", () => {
    expect(() => imageSize(Buffer.alloc(24))).toThrow();
  });
});
