import {
  SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE,
  getChartImageBlob,
  measureScrollContent,
  showScrollContent,
} from "./save-chart-image";

describe("getChartImageBlob", () => {
  it("returns null when the chart is not in the DOM", async () => {
    const blob = await getChartImageBlob({
      selector: "#missing-chart",
      includeBranding: false,
    });

    expect(blob).toBeNull();
  });
});

interface SetupOpts {
  scrollHeight: number;
  clientHeight: number;
  scrollWidth?: number;
  clientWidth?: number;
  childHeights?: number[];
  isMarked?: boolean;
}

const setup = ({
  scrollHeight,
  clientHeight,
  scrollWidth = 400,
  clientWidth = 400,
  childHeights = [],
  isMarked = true,
}: SetupOpts) => {
  const chart = document.createElement("div");
  const content = document.createElement("div");
  if (isMarked) {
    content.setAttribute(SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE, "true");
  }
  Object.defineProperties(content, {
    scrollHeight: { value: scrollHeight },
    clientHeight: { value: clientHeight },
    scrollWidth: { value: scrollWidth },
    clientWidth: { value: clientWidth },
  });
  const children = childHeights.map((height) => {
    const child = document.createElement("div");
    jest
      .spyOn(child, "getBoundingClientRect")
      .mockReturnValue(new DOMRect(0, 0, 100, height));
    return child;
  });
  content.append(...children);
  chart.append(content);
  return { chart, children };
};

describe("measureScrollContent", () => {
  it("measures the content scrolled out of view, and each child of the container", () => {
    const { chart } = setup({
      scrollHeight: 900,
      clientHeight: 300,
      childHeights: [294, 294, 294],
    });

    expect(measureScrollContent(chart)).toEqual({
      hiddenWidth: 0,
      hiddenHeight: 600,
      childHeights: [294, 294, 294],
    });
  });

  it("measures the content scrolled out of view sideways", () => {
    const { chart } = setup({
      scrollHeight: 300,
      clientHeight: 300,
      scrollWidth: 1200,
      clientWidth: 400,
      childHeights: [300],
    });

    expect(measureScrollContent(chart)).toEqual({
      hiddenWidth: 800,
      hiddenHeight: 0,
      childHeights: [300],
    });
  });

  it.each<{ name: string; opts: SetupOpts }>([
    {
      name: "all of the content is in view",
      opts: { scrollHeight: 300, clientHeight: 300 },
    },
    {
      name: "no container is marked as scrolling",
      opts: { scrollHeight: 900, clientHeight: 300, isMarked: false },
    },
  ])("returns nothing when $name", ({ opts }) => {
    expect(measureScrollContent(setup(opts).chart)).toBeNull();
  });
});

describe("showScrollContent", () => {
  afterEach(() => {
    document.body.replaceChildren();
  });

  it("makes the chart as wide and as tall as asked, and keeps the height of each child of the container", () => {
    const { chart, children } = setup({
      scrollHeight: 900,
      clientHeight: 300,
      childHeights: [294, 28],
    });
    // jsdom computes a position only for an element in the document that sets one.
    chart.style.position = "static";
    document.body.append(chart);

    showScrollContent(
      chart,
      { width: 1200, height: 1000 },
      { hiddenWidth: 800, hiddenHeight: 600, childHeights: [294, 28] },
    );

    expect(chart).toHaveStyle({
      flex: "none",
      position: "relative",
      width: "1200px",
      height: "1000px",
    });
    expect(children[0]).toHaveStyle({ flex: "0 0 294px" });
    expect(children[1]).toHaveStyle({ flex: "0 0 28px" });
  });

  it("leaves the width of a chart that hides nothing sideways", () => {
    const { chart } = setup({ scrollHeight: 900, clientHeight: 300 });
    chart.style.width = "50%";

    showScrollContent(
      chart,
      { width: 400, height: 900 },
      { hiddenWidth: 0, hiddenHeight: 600, childHeights: [] },
    );

    expect(chart).toHaveStyle({ width: "50%", height: "900px" });
  });

  it("keeps the position of a chart that already has one", () => {
    const { chart } = setup({ scrollHeight: 900, clientHeight: 300 });
    chart.style.position = "absolute";
    document.body.append(chart);

    showScrollContent(
      chart,
      { width: 400, height: 900 },
      { hiddenWidth: 0, hiddenHeight: 600, childHeights: [] },
    );

    expect(chart).toHaveStyle({ position: "absolute" });
  });
});
