import html2canvas from "html2canvas-pro";

import { defer } from "metabase/utils/promise";

import {
  DASHBOARD_HEADER_PARAMETERS_PDF_EXPORT_NODE_ID,
  DASHBOARD_PDF_EXPORT_ROOT_ID,
  findPageBreakCandidates,
  getPageBreaks,
  saveDashboardPdf,
  saveElementPdf,
} from "./save-dashboard-pdf";

// What the export asks jsPDF to do, in order: jsPDF can't build a file from jsdom's canvases.
const mockPdfCalls: unknown[][] = [];

jest.mock("jspdf", () => ({
  __esModule: true,
  default: class {
    constructor(...args: unknown[]) {
      mockPdfCalls.push(["new", ...args]);
    }
    deletePage(...args: unknown[]) {
      mockPdfCalls.push(["deletePage", ...args]);
    }
    addPage(...args: unknown[]) {
      mockPdfCalls.push(["addPage", ...args]);
    }
    setFillColor(...args: unknown[]) {
      mockPdfCalls.push(["setFillColor", ...args]);
    }
    rect(...args: unknown[]) {
      mockPdfCalls.push(["rect", ...args]);
    }
    addImage(_pageCanvas: unknown, ...args: unknown[]) {
      mockPdfCalls.push(["addImage", ...args]);
    }
    link(...args: unknown[]) {
      mockPdfCalls.push(["link", ...args]);
    }
    save(...args: unknown[]) {
      mockPdfCalls.push(["save", ...args]);
    }
  },
}));

jest.mock("html2canvas-pro", () => ({ __esModule: true, default: jest.fn() }));

const GRID_WIDTH = 800;
const GRID_HEIGHT = 3000;

// The second card is a table whose rows may end a page.
const CARDS = [
  { top: 0, bottom: 900 },
  { top: 900, bottom: 1800, rowBottom: 1350 },
  { top: 1800, bottom: 2700 },
  { top: 2700, bottom: 3000 },
];

const rect = (top: number, bottom: number) =>
  new DOMRect(0, top, GRID_WIDTH, bottom - top);

const createCard = ({ top, bottom, rowBottom }: (typeof CARDS)[number]) => {
  const card = document.createElement("div");
  jest.spyOn(card, "getBoundingClientRect").mockReturnValue(rect(top, bottom));

  if (rowBottom !== undefined) {
    const row = document.createElement("div");
    row.setAttribute("data-allow-page-break-after", "true");
    jest
      .spyOn(row, "getBoundingClientRect")
      .mockReturnValue(rect(rowBottom - 30, rowBottom));
    card.append(row);
  }

  return card;
};

// An image of the size html2canvas makes: the requested size at its render scale.
const mockHtml2canvas = () =>
  jest.mocked(html2canvas).mockImplementation(async (_element, options) => {
    const scale = options?.scale ?? 1;
    const image = document.createElement("canvas");
    image.width = Math.floor((options?.width ?? 0) * scale);
    image.height = Math.floor((options?.height ?? 0) * scale);
    return image;
  });

// Each page's slice of the html2canvas image, as [x, y, width, height] in the image's pixels.
const getPageSliceRects = () =>
  jest
    .mocked(CanvasRenderingContext2D.prototype.drawImage)
    .mock.calls.map(([, sourceX, sourceY, sourceWidth, sourceHeight]) => [
      sourceX,
      sourceY,
      sourceWidth,
      sourceHeight,
    ]);

const pdfCallsOf = (pdfCalls: unknown[][], name: string) =>
  pdfCalls.filter(([callName]) => callName === name).map(([, ...args]) => args);

type SetupOpts = { includeBranding: boolean };

const setup = async ({ includeBranding }: SetupOpts) => {
  document.documentElement.style.setProperty(
    "--mb-color-bg-dashboard",
    "#f9fbfc",
  );

  const root = document.createElement("div");
  root.id = DASHBOARD_PDF_EXPORT_ROOT_ID;
  const parameters = document.createElement("div");
  parameters.id = DASHBOARD_HEADER_PARAMETERS_PDF_EXPORT_NODE_ID;
  const grid = document.createElement("div");
  grid.className = "react-grid-layout";
  Object.defineProperty(grid, "offsetWidth", { value: GRID_WIDTH });
  Object.defineProperty(grid, "offsetHeight", { value: GRID_HEIGHT });
  jest.spyOn(grid, "getBoundingClientRect").mockReturnValue(rect(0, 3000));

  CARDS.forEach((bounds, index) => {
    const card = createCard(bounds);
    card.setAttribute("data-dashcard-key", String(index));
    grid.append(card);
  });

  root.append(parameters, grid);
  document.body.append(root);

  mockHtml2canvas();
  const drawImage = jest.spyOn(CanvasRenderingContext2D.prototype, "drawImage");

  await saveDashboardPdf({
    fileName: "Sales.pdf",
    selector: `#${DASHBOARD_PDF_EXPORT_ROOT_ID}`,
    parametersNodeSelector: `#${DASHBOARD_HEADER_PARAMETERS_PDF_EXPORT_NODE_ID}`,
    dashboardName: "Sales",
    includeBranding,
  });

  const [[canvasElement, canvasOptions]] = jest.mocked(html2canvas).mock.calls;
  const { onclone, cspNonce, ...otherCanvasOptions } = canvasOptions ?? {};

  return {
    grid,
    canvasElement,
    canvasOptions: otherCanvasOptions,
    // Where each page's slice starts and how tall it is, from the image html2canvas made.
    pageSlices: drawImage.mock.calls.map(([, , sourceY, , sourceHeight]) => [
      sourceY,
      sourceHeight,
    ]),
    pdfCalls: mockPdfCalls,
  };
};

// jsdom has no `document.fonts`.
const fontsLoaded = defer<FontFaceSet>();
fontsLoaded.resolve();

type ElementSetupOpts = {
  style?: string;
  devicePixelRatio?: number;
  fontsReady?: Promise<FontFaceSet>;
};

const setupElement = ({
  style,
  devicePixelRatio = 1,
  fontsReady = fontsLoaded.promise,
}: ElementSetupOpts = {}) => {
  window.devicePixelRatio = devicePixelRatio;
  const fonts: Pick<FontFaceSet, "ready"> = { ready: fontsReady };
  Object.defineProperty(document, "fonts", {
    configurable: true,
    value: fonts,
  });

  const parent = document.createElement("div");
  const element = document.createElement("div");
  element.className = "report";
  if (style !== undefined) {
    element.style.cssText = style;
  }
  jest.spyOn(element, "offsetWidth", "get").mockReturnValue(GRID_WIDTH);
  const offsetHeight = jest
    .spyOn(element, "offsetHeight", "get")
    .mockReturnValue(GRID_HEIGHT);
  jest
    .spyOn(element, "getBoundingClientRect")
    .mockReturnValue(rect(0, GRID_HEIGHT));
  element.append(...CARDS.map(createCard));

  // Chrome computes a top padding for every element, jsdom only for one that a rule gives it.
  const stylesheet = document.createElement("style");
  stylesheet.textContent = ".report { padding: 16px; }";

  parent.append(element);
  document.body.append(stylesheet, parent);

  mockHtml2canvas();
  jest.spyOn(CanvasRenderingContext2D.prototype, "drawImage");

  return { element, offsetHeight };
};

afterEach(() => {
  document.body.innerHTML = "";
  mockPdfCalls.length = 0;
  jest.mocked(html2canvas).mockReset();
  jest.restoreAllMocks();
  window.devicePixelRatio = 1;
  Reflect.deleteProperty(document, "fonts");
});

describe("saveDashboardPdf", () => {
  // jsdom gives the header and the parameters no height, so above the cards there are only their 12px margins, plus
  // 52px of branding when it's included.
  it("cuts the dashboard into pages between its cards, below the header, the parameters and the branding", async () => {
    const { grid, canvasElement, canvasOptions, pageSlices, pdfCalls } =
      await setup({ includeBranding: true });

    expect(canvasElement).toBe(grid);
    expect(canvasOptions).toEqual({
      height: 3076,
      width: 800,
      useCORS: true,
      backgroundColor: "#F9FBFC",
      scale: 1,
    });
    expect(pageSlices).toEqual([
      [0, 976],
      [976, 900],
      [1876, 900],
      [2776, 300],
    ]);
    expect(pdfCallsOf(pdfCalls, "addPage")).toEqual([
      [[832, 1008]],
      [[832, 932]],
      [[832, 932]],
      [[832, 1028]],
    ]);
    expect(pdfCallsOf(pdfCalls, "addImage")).toEqual([
      ["JPEG", 16, 16, 800, 976],
      ["JPEG", 16, 16, 800, 900],
      ["JPEG", 16, 16, 800, 900],
      ["JPEG", 16, 16, 800, 300],
    ]);
    expect(pdfCallsOf(pdfCalls, "link")).toEqual([
      [
        16,
        16,
        800,
        52,
        {
          url: "https://www.metabase.com?utm_source=product&utm_medium=export&utm_campaign=exports_branding&utm_content=pdf_export",
        },
      ],
    ]);
    expect(pdfCallsOf(pdfCalls, "save")).toEqual([["Sales.pdf"]]);
  });

  it("leaves out the branding and its link without branding", async () => {
    const { canvasOptions, pageSlices, pdfCalls } = await setup({
      includeBranding: false,
    });

    expect(canvasOptions).toEqual({
      height: 3024,
      width: 800,
      useCORS: true,
      backgroundColor: "#F9FBFC",
      scale: 1,
    });
    expect(pageSlices).toEqual([
      [0, 924],
      [924, 900],
      [1824, 900],
      [2724, 300],
    ]);
    expect(pdfCallsOf(pdfCalls, "addPage")).toEqual([
      [[832, 956]],
      [[832, 932]],
      [[832, 932]],
      [[832, 1028]],
    ]);
    expect(pdfCallsOf(pdfCalls, "link")).toEqual([]);
    expect(pdfCallsOf(pdfCalls, "save")).toEqual([["Sales.pdf"]]);
  });
});

describe("saveElementPdf", () => {
  const exportElement = (element: HTMLElement) =>
    saveElementPdf({ element, fileName: "Report.pdf", includeBranding: true });

  it.each([
    {
      name: "a padding shorthand with var()",
      style: "--pad: 24px; padding: var(--pad)",
    },
    { name: "an !important top padding", style: "padding-top: 8px !important" },
    { name: "no style attribute", style: undefined },
  ])(
    "leaves the element's style attribute as it was, with $name",
    async ({ style }) => {
      const { element } = setupElement({ style });
      // Without its children: equal nodes have equal attributes, and a missing attribute differs from an empty one.
      const elementBefore = element.cloneNode(false);

      await exportElement(element);

      expect(element.cloneNode(false)).toEqual(elementBefore);
    },
  );

  it("takes each page slice at the scale html2canvas rendered the element at, at a device pixel ratio of 3", async () => {
    const { element } = setupElement({ devicePixelRatio: 3 });

    await exportElement(element);

    const [[, canvasOptions]] = jest.mocked(html2canvas).mock.calls;
    expect(canvasOptions?.scale).toBe(2);
    expect(getPageSliceRects()).toEqual([
      [0, 0, 1600, 1800],
      [0, 1800, 1600, 1800],
      [0, 3600, 1600, 1800],
      [0, 5400, 1600, 600],
    ]);
  });

  it("measures the element's height only after its fonts have loaded", async () => {
    const fontsReady = defer<FontFaceSet>();
    const { element, offsetHeight } = setupElement({
      fontsReady: fontsReady.promise,
    });

    const exported = exportElement(element);
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(offsetHeight).not.toHaveBeenCalled();

    fontsReady.resolve();
    await exported;
    expect(offsetHeight).toHaveBeenCalled();
  });
});

describe("save-dashboard-pdf", () => {
  describe("findPageBreakCandidates", () => {
    it("should find a potential page break between two cards", () => {
      const cards = [
        { top: 0, bottom: 99, height: 99, allowedBreaks: new Set<number>() },
        {
          top: 100,
          bottom: 200,
          height: 100,
          allowedBreaks: new Set<number>(),
        },
      ];

      const breaks = findPageBreakCandidates(cards);
      expect(breaks).toEqual([99]);
    });

    it("should include allowed breaks within cards", () => {
      const cards = [
        {
          top: 0,
          bottom: 300,
          height: 300,
          allowedBreaks: new Set<number>([100, 200]),
        },
        {
          top: 300,
          bottom: 400,
          height: 100,
          allowedBreaks: new Set<number>(),
        },
      ];

      const breaks = findPageBreakCandidates(cards);
      expect(breaks).toEqual([100, 200, 300]);
    });

    it("should respect offset parameter", () => {
      const cards = [
        { top: 0, bottom: 100, height: 100, allowedBreaks: new Set<number>() },
        {
          top: 100,
          bottom: 200,
          height: 100,
          allowedBreaks: new Set<number>(),
        },
      ];

      const breaks = findPageBreakCandidates(cards, 50);
      expect(breaks).toEqual([150]);
    });

    it("should not include breaks that would trim any cards", () => {
      const cards = [
        {
          top: 0,
          bottom: 99,
          height: 99,
          allowedBreaks: new Set<number>([
            20, // the only break that would not trim any of the cards
            80,
          ]),
        },
        {
          top: 100,
          bottom: 200,
          height: 100,
          allowedBreaks: new Set<number>(),
        },
        {
          top: 50,
          bottom: 150,
          height: 100,
          allowedBreaks: new Set<number>(),
        },
      ];

      const breaks = findPageBreakCandidates(cards);
      expect(breaks).toEqual([20]);
    });
  });

  describe("getPageBreaks", () => {
    it("should return empty array when all cards fit in one page", () => {
      const cards = [
        { top: 0, bottom: 100, height: 100, allowedBreaks: new Set<number>() },
        {
          top: 100,
          bottom: 200,
          height: 100,
          allowedBreaks: new Set<number>(),
        },
      ];

      const breaks = getPageBreaks(cards, 300, 200, 100);
      expect(breaks).toEqual([]);
    });

    it("should choose break points close to optimal page height", () => {
      const cards = [
        { top: 0, bottom: 250, height: 250, allowedBreaks: new Set<number>() },
        { top: 250, bottom: 300, height: 50, allowedBreaks: new Set<number>() },
        {
          top: 300,
          bottom: 500,
          height: 200,
          allowedBreaks: new Set<number>(),
        },
      ];

      const optimalPageHeight = 270;
      const breaks = getPageBreaks(cards, optimalPageHeight, 500, 100);
      expect(breaks).toEqual([250]); // The page break at 250 is the closest to the optimal page height of 270
    });

    it("should create multiple breaks for very long content", () => {
      const cards = [
        { top: 0, bottom: 200, height: 200, allowedBreaks: new Set<number>() },
        {
          top: 200,
          bottom: 400,
          height: 200,
          allowedBreaks: new Set<number>(),
        },
        {
          top: 400,
          bottom: 600,
          height: 200,
          allowedBreaks: new Set<number>(),
        },
      ];

      const breaks = getPageBreaks(cards, 200, 600, 100);
      expect(breaks).toEqual([200, 400]);
    });

    it("should allow breaks that respect minimum page size", () => {
      const cards = [
        { top: 0, bottom: 100, height: 100, allowedBreaks: new Set<number>() },
        {
          top: 100,
          bottom: 250,
          height: 150,
          allowedBreaks: new Set<number>(),
        },
        { top: 250, bottom: 300, height: 50, allowedBreaks: new Set<number>() },
      ];

      const breaks = getPageBreaks(cards, 200, 300, 100);
      expect(breaks).toEqual([250]);
    });

    it("should not break if it would create pages smaller than minimum size", () => {
      const cards = [
        { top: 0, bottom: 150, height: 150, allowedBreaks: new Set<number>() },
        {
          top: 150,
          bottom: 400,
          height: 250,
          allowedBreaks: new Set<number>(),
        },
      ];

      // With minPageHeight of 200, breaking at 150 would create a first page
      // of only 150px height, which is less than minimum, so no breaks should occur
      const breaks = getPageBreaks(cards, 250, 400, 200);
      expect(breaks).toEqual([]);
    });
  });
});
