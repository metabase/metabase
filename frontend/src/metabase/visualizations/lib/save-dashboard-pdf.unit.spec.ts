import html2canvas from "html2canvas-pro";

import {
  findPageBreakCandidates,
  getPageBreaks,
  groupPagesByCapture,
  saveDashboardPdf,
} from "./save-dashboard-pdf";

jest.mock("html2canvas-pro", () => ({ __esModule: true, default: jest.fn() }));

const mockPdf = {
  setFillColor: jest.fn(() => {}),
  deletePage: jest.fn(() => {}),
  addPage: jest.fn(() => {}),
  rect: jest.fn(() => {}),
  addImage: jest.fn(() => {}),
  link: jest.fn(() => {}),
  save: jest.fn((_fileName: string) => {}),
};

jest.mock("jspdf", () => ({
  __esModule: true,
  default: jest.fn(() => mockPdf),
}));

const CONTENT_WIDTH = 10000;
const CARD_HEIGHT = 40000;
const ROW_HEIGHT = 1000;

const setBoundingRect = (element: HTMLElement, top: number, bottom: number) => {
  element.getBoundingClientRect = () =>
    new DOMRect(0, top, CONTENT_WIDTH, bottom - top);
};

const setupTallTableDashboard = () => {
  const root = document.createElement("div");
  root.id = "dashboard-root";
  const grid = document.createElement("div");
  grid.className = "react-grid-layout";
  Object.defineProperty(grid, "offsetWidth", { value: CONTENT_WIDTH });
  Object.defineProperty(grid, "offsetHeight", { value: CARD_HEIGHT });
  setBoundingRect(grid, 0, CARD_HEIGHT);

  const card = document.createElement("div");
  card.setAttribute("data-dashcard-key", "1");
  setBoundingRect(card, 0, CARD_HEIGHT);

  const rowCount = CARD_HEIGHT / ROW_HEIGHT - 1;
  Array.from({ length: rowCount }, (_, index) => {
    const row = document.createElement("div");
    row.setAttribute("data-allow-page-break-after", "true");
    setBoundingRect(row, index * ROW_HEIGHT, (index + 1) * ROW_HEIGHT);
    return row;
  }).forEach((row) => card.append(row));

  grid.append(card);
  root.append(grid);
  document.body.append(root);
};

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

    it("should keep row breaks of table card that is last card on dashboard", () => {
      const cards = [
        {
          top: 0,
          bottom: 300,
          height: 300,
          allowedBreaks: new Set<number>([100, 200]),
        },
      ];

      const breaks = findPageBreakCandidates(cards);
      expect(breaks).toEqual([100, 200]);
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

  describe("groupPagesByCapture", () => {
    it("should start new capture when page would exceed maximum capture height", () => {
      expect(groupPagesByCapture([100, 200, 300, 400], 200)).toEqual([
        { top: 0, bottom: 200, pageEnds: [100, 200] },
        { top: 200, bottom: 400, pageEnds: [300, 400] },
      ]);
    });

    it("should capture page taller than maximum capture height on its own", () => {
      expect(groupPagesByCapture([100, 500, 600], 200)).toEqual([
        { top: 0, bottom: 100, pageEnds: [100] },
        { top: 100, bottom: 500, pageEnds: [500] },
        { top: 500, bottom: 600, pageEnds: [600] },
      ]);
    });
  });

  describe("saveDashboardPdf", () => {
    afterEach(() => {
      document.documentElement.style.removeProperty("--mb-color-bg-dashboard");
      document.body.innerHTML = "";
      jest.restoreAllMocks();
    });

    it("should export dashboard taller than canvas size limit in several captures", async () => {
      const captures: HTMLCanvasElement[] = [];
      jest.mocked(html2canvas).mockImplementation(async (_element, options) => {
        const canvas = document.createElement("canvas");
        canvas.width = (options?.width ?? 0) * (options?.scale ?? 1);
        canvas.height = (options?.height ?? 0) * (options?.scale ?? 1);
        captures.push(canvas);
        return canvas;
      });
      const drawImage = jest.spyOn(
        CanvasRenderingContext2D.prototype,
        "drawImage",
      );
      document.documentElement.style.setProperty(
        "--mb-color-bg-dashboard",
        "#ffffff",
      );
      setupTallTableDashboard();

      await saveDashboardPdf({
        fileName: "dashboard.pdf",
        selector: "#dashboard-root",
        parametersNodeSelector: "#dashboard-parameters",
        dashboardName: "Dashboard",
        includeBranding: false,
      });

      expect(
        jest
          .mocked(html2canvas)
          .mock.calls.map(([, options]) => [options?.y, options?.height]),
      ).toEqual([
        [0, 23012],
        [23012, 17000],
      ]);
      expect(
        drawImage.mock.calls.map(([image, , sourceY, , sourceHeight]) => [
          captures.findIndex((capture) => capture === image),
          sourceY,
          sourceHeight,
        ]),
      ).toEqual([
        [0, 0, 11012],
        [0, 11012, 12000],
        [1, 0, 12000],
        [1, 12000, 5000],
      ]);
      expect(mockPdf.save).toHaveBeenCalledWith("dashboard.pdf");
    });
  });
});
