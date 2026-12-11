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
  childHeights?: number[];
  isMarked?: boolean;
}

const setup = ({
  scrollHeight,
  clientHeight,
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
      hiddenHeight: 600,
      childHeights: [294, 294, 294],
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
  it("makes the chart as tall as asked, and keeps the height of each child of the container", () => {
    const { chart, children } = setup({
      scrollHeight: 900,
      clientHeight: 300,
      childHeights: [294, 28],
    });

    showScrollContent(chart, 1000, {
      hiddenHeight: 600,
      childHeights: [294, 28],
    });

    expect(chart).toHaveStyle({ height: "1000px" });
    expect(children[0]).toHaveStyle({ flex: "0 0 294px" });
    expect(children[1]).toHaveStyle({ flex: "0 0 28px" });
  });
});
