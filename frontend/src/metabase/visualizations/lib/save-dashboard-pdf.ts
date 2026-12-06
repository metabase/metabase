import Color from "color";
import { t } from "ttag";

import { isStorybookActive } from "metabase/env";
import { getCspNonce } from "metabase/utils/csp";
import { openImageBlobOnStorybook } from "metabase/utils/loki-utils";
import {
  fixParameterLegendOffsetForExport,
  resolveSvgVarPaint,
  restoreNestedSvgOverflow,
} from "metabase/viz-core";
import type { Dashboard } from "metabase-types/api";

import {
  createBrandingElement,
  getBrandingConfig,
  getBrandingSize,
} from "./exports-branding-utils";
import { SAVING_DOM_IMAGE_CLASS } from "./save-chart-image";

// DOM ids on exportable nodes so the PDF exporter and downloads thunk can find them
export const DASHBOARD_PDF_EXPORT_ROOT_ID =
  "Dashboard-Parameters-And-Cards-Container";
export const DASHBOARD_HEADER_PARAMETERS_PDF_EXPORT_NODE_ID =
  "Dashboard-Parameters-Content";

const TARGET_ASPECT_RATIO = 21 / 17;
const MAX_CANVAS_SIZE = 32767;

interface DashCardBounds {
  top: number;
  bottom: number;
  height: number;
  allowedBreaks: Set<number>;
}

const getSortedDashCardBounds = (node: HTMLElement): DashCardBounds[] => {
  const dashCards = Array.from(node.querySelectorAll("[data-dashcard-key]"));
  const parentOffset = node.getBoundingClientRect().top;

  return dashCards
    .map((card) => {
      const rect = card.getBoundingClientRect();

      // Table cards allow having page breaks
      const allowedBreaks = new Set(
        Array.from(card.querySelectorAll("[data-allow-page-break-after]"))
          .map((el) => el.getBoundingClientRect().bottom - parentOffset)
          .filter(isFinite),
      );

      return {
        top: Math.round(rect.top - parentOffset),
        bottom: Math.round(rect.bottom - parentOffset),
        height: Math.round(rect.height),
        allowedBreaks,
      };
    })
    .sort((a, b) => a.top - b.top);
};

export const findPageBreakCandidates = (
  cards: DashCardBounds[],
  offset = 0,
): number[] => {
  if (cards.length === 0) {
    return [];
  }

  const maxBottom = Math.max(...cards.map((card) => card.bottom));

  const possibleBreaks = new Set(
    cards
      .flatMap((card) => [card.bottom, ...card.allowedBreaks])
      .filter((pageBreak) => pageBreak < maxBottom),
  );

  for (const card of cards) {
    for (const breakCandidate of Array.from(possibleBreaks)) {
      const isWithinDashcard =
        breakCandidate > card.top && breakCandidate < card.bottom;
      const isAllowedBreak = card.allowedBreaks.has(breakCandidate);

      if (isWithinDashcard && !isAllowedBreak) {
        possibleBreaks.delete(breakCandidate);
      }
    }
  }

  const sortedBreaks = Array.from(possibleBreaks).sort((a, b) => a - b);
  return sortedBreaks.map((pageBreak) => pageBreak + offset);
};

export const getPageBreaks = (
  sortedCards: DashCardBounds[],
  optimalPageHeight: number,
  totalHeight: number,
  minPageHeight: number,
  offset = 0,
): number[] => {
  if (sortedCards.length === 0) {
    return [];
  }

  const pageBreakCandidates = findPageBreakCandidates(sortedCards, offset);
  const canFitAllCardsInOnePage = optimalPageHeight >= totalHeight;

  if (pageBreakCandidates.length === 0 || canFitAllCardsInOnePage) {
    return [];
  }

  const result: number[] = [];
  let currentPageStart = 0;
  let candidateIndex = 0;

  while (currentPageStart < totalHeight) {
    const targetBreakPoint = currentPageStart + optimalPageHeight;

    while (
      candidateIndex < pageBreakCandidates.length &&
      pageBreakCandidates[candidateIndex] <= currentPageStart + minPageHeight
    ) {
      candidateIndex++;
    }

    if (candidateIndex >= pageBreakCandidates.length) {
      break;
    }

    let bestBreak = pageBreakCandidates[candidateIndex];

    if (candidateIndex + 1 < pageBreakCandidates.length) {
      const nextBreak = pageBreakCandidates[candidateIndex + 1];
      const currentDiff = Math.abs(targetBreakPoint - bestBreak);
      const nextDiff = Math.abs(targetBreakPoint - nextBreak);
      if (nextDiff < currentDiff) {
        bestBreak = nextBreak;
        candidateIndex++;
      }
    }

    result.push(bestBreak);
    currentPageStart = bestBreak;
  }

  return result;
};

interface PageCapture {
  top: number;
  bottom: number;
  pageEnds: number[];
}

export const groupPagesByCapture = (
  pageEnds: number[],
  maxCaptureHeight: number,
): PageCapture[] =>
  pageEnds.reduce<PageCapture[]>((captures, pageEnd) => {
    const lastCapture = captures.at(-1);

    if (lastCapture && pageEnd - lastCapture.top <= maxCaptureHeight) {
      const extendedCapture = {
        top: lastCapture.top,
        bottom: pageEnd,
        pageEnds: [...lastCapture.pageEnds, pageEnd],
      };
      return [...captures.slice(0, -1), extendedCapture];
    }

    const top = lastCapture?.bottom ?? 0;
    return [...captures, { top, bottom: pageEnd, pageEnds: [pageEnd] }];
  }, []);

const createHeaderElement = (dashboardName: string, marginBottom: number) => {
  const header = document.createElement("div");
  header.style.cssText = `
    font-family: "Lato", sans-serif;
    font-size: 24px;
    font-weight: 700;
    color: var(--mb-color-text-primary);
    border-bottom: 1px solid var(--mb-color-border-neutral);
    padding: 24px 16px 16px 16px;
    margin-bottom: ${marginBottom}px;
  `;
  header.textContent = dashboardName;
  return header;
};

const HEADER_MARGIN_BOTTOM = 12;
const PARAMETERS_MARGIN_BOTTOM = 12;
const PAGE_PADDING = 16;

interface SavePdfProps {
  fileName: string;
  selector: string;
  parametersNodeSelector: string;
  dashboardName: string;
  includeBranding: boolean;
}

async function isValidColor(str: string) {
  const { default: jspdf } = await import("jspdf");
  const pdf = new jspdf();
  try {
    pdf.setFillColor(str);
    return true;
  } catch {
    console.warn(`Unsupported color string: "${str}"`);
    return false;
  }
}

export const saveDashboardPdf = async ({
  fileName,
  selector,
  parametersNodeSelector,
  dashboardName,
  includeBranding,
}: SavePdfProps) => {
  const dashboardRoot = document.querySelector(selector);
  const gridNode = dashboardRoot?.querySelector(".react-grid-layout");

  if (!gridNode || !(gridNode instanceof HTMLElement)) {
    console.warn("No dashboard content found", selector);
    return;
  }
  const cardsBounds = getSortedDashCardBounds(gridNode);

  const pdfHeader = createHeaderElement(dashboardName, HEADER_MARGIN_BOTTOM);
  const parametersNode = dashboardRoot
    ?.querySelector(parametersNodeSelector)
    ?.cloneNode(true);

  let parametersHeight = 0;
  if (parametersNode instanceof HTMLElement) {
    gridNode.append(parametersNode);
    parametersNode.style.cssText = `margin-bottom: ${PARAMETERS_MARGIN_BOTTOM}px`;
    parametersHeight =
      parametersNode.getBoundingClientRect().height + PARAMETERS_MARGIN_BOTTOM;
    gridNode.removeChild(parametersNode);
  }

  gridNode.appendChild(pdfHeader);
  const headerHeight =
    pdfHeader.getBoundingClientRect().height + HEADER_MARGIN_BOTTOM;
  gridNode.removeChild(pdfHeader);

  const contentWidth = gridNode.offsetWidth;
  const width = contentWidth + PAGE_PADDING * 2;

  const size = getBrandingSize(width);
  const brandingHeight = getBrandingConfig(size).h;
  const verticalOffset =
    headerHeight + parametersHeight + (includeBranding ? brandingHeight : 0);
  const contentHeight = gridNode.offsetHeight + verticalOffset;

  const rawBackgroundColor = getComputedStyle(document.documentElement)
    .getPropertyValue("--mb-color-bg-dashboard")
    .trim();
  let backgroundColor =
    rawBackgroundColor === "transparent"
      ? "transparent"
      : Color(rawBackgroundColor).hex();

  if (!(await isValidColor(backgroundColor))) {
    backgroundColor = "white"; // Fallback to white if the color is invalid
  }

  const scale = Math.min(window.devicePixelRatio || 1, 2);

  const { default: html2canvas } = await import("html2canvas-pro");
  const captureContent = (top: number, height: number) =>
    html2canvas(gridNode, {
      y: top,
      height,
      width: contentWidth,
      useCORS: true,
      backgroundColor,
      scale,
      // We have patched html2canvas so that we can use our Nonce token. Without the patch, it complains
      // that the token is not long enough
      cspNonce: getCspNonce(),
      onclone: (_doc: Document, node: HTMLElement) => {
        node.classList.add(SAVING_DOM_IMAGE_CLASS);
        node.style.height = `${contentHeight}px`;
        node.style.backgroundColor = backgroundColor;

        // Handle all dashboard card containers and their children
        const dashboardCards = node.querySelectorAll("[data-dashcard-key]");
        dashboardCards.forEach((card) => {
          if (card instanceof HTMLElement) {
            // Set background color for the card container
            card.style.backgroundColor = backgroundColor;

            // Remove any box shadows that might cause grey borders
            card.style.boxShadow = "none";

            // Set a clean border if needed
            card.style.border = "1px solid var(--mb-color-border-neutral)";
          }
        });

        if (parametersNode instanceof HTMLElement) {
          fixParameterLegendOffsetForExport(parametersNode);
          node.insertBefore(parametersNode, node.firstChild);
        }
        node.insertBefore(pdfHeader, node.firstChild);

        if (includeBranding) {
          const branding = createBrandingElement(size);
          node.insertBefore(branding, node.firstChild);
        }

        resolveSvgVarPaint(node);
        restoreNestedSvgOverflow(node);
      },
    });

  // For Storybook/Loki visual testing, display the canvas as an image and skip PDF generation
  if (isStorybookActive) {
    const image = await captureContent(0, contentHeight);
    const blob = await new Promise<Blob | null>((resolve) =>
      image.toBlob(resolve, "image/png"),
    );
    if (blob) {
      openImageBlobOnStorybook({ canvas: image, blob });
    }
    return;
  }

  const { default: jspdf } = await import("jspdf");

  // Page page height cannot be smaller than page width otherwise the content will be cut off
  // or the page should have a landscape orientation.
  const minPageHeight = contentWidth;
  const optimalPageHeight = Math.round(width * TARGET_ASPECT_RATIO);
  const pageBreaks = getPageBreaks(
    cardsBounds,
    optimalPageHeight - PAGE_PADDING * 2,
    contentHeight,
    minPageHeight,
    verticalOffset,
  );

  const pdf = new jspdf({
    unit: "px",
    hotfixes: ["px_scaling"],
  });

  // Remove initial empty page
  pdf.deletePage(1);

  const pageEnds = [...pageBreaks, contentHeight];
  const captures = groupPagesByCapture(
    pageEnds,
    Math.floor(MAX_CANVAS_SIZE / scale),
  );
  let prevBreak = 0;

  for (const capture of captures) {
    const image = await captureContent(
      capture.top,
      capture.bottom - capture.top,
    );

    capture.pageEnds.forEach((pageBreak) => {
      const isFirstPage = prevBreak === 0;
      const isLastPage = pageBreak === contentHeight;
      const pageBreaksDiff = pageBreak - prevBreak;

      // Special case for the last page: if it is too short expand its height
      // to optimalPageHeight to avoid its being trimmed horizontally
      const pageHeight = !isLastPage
        ? pageBreaksDiff + PAGE_PADDING * 2
        : Math.max(pageBreaksDiff + PAGE_PADDING * 2, optimalPageHeight);

      pdf.addPage([width, pageHeight]);

      // Add background color to the page
      pdf.setFillColor(backgroundColor);
      pdf.rect(0, 0, width, pageHeight, "F");

      // Calculate the source and destination dimensions for this page slice
      const sourceY = prevBreak - capture.top;
      const sourceHeight = pageBreaksDiff;

      // Single page canvas
      const pageCanvas = document.createElement("canvas");

      pageCanvas.width = contentWidth * scale;
      pageCanvas.height = sourceHeight * scale;
      const ctx = pageCanvas.getContext("2d");

      if (ctx) {
        ctx.drawImage(
          image,
          0,
          sourceY * scale,
          contentWidth * scale,
          sourceHeight * scale,
          0,
          0,
          contentWidth * scale,
          sourceHeight * scale,
        );

        pdf.addImage(
          pageCanvas,
          "JPEG",
          PAGE_PADDING,
          PAGE_PADDING,
          contentWidth,
          sourceHeight,
        );

        if (isFirstPage && includeBranding) {
          const url =
            "https://www.metabase.com?utm_source=product&utm_medium=export&utm_campaign=exports_branding&utm_content=pdf_export";

          pdf.link(PAGE_PADDING, PAGE_PADDING, contentWidth, brandingHeight, {
            url,
          });
        }
      }

      pageCanvas.width = 0;
      pageCanvas.height = 0;

      prevBreak = pageBreak;
    });

    image.width = 0;
    image.height = 0;
  }

  pdf.save(fileName);
};

export const getExportTabAsPdfButtonText = (tabs: Dashboard["tabs"]) => {
  return Array.isArray(tabs) && tabs.length > 1
    ? t`Export tab as PDF`
    : t`Export as PDF`;
};
