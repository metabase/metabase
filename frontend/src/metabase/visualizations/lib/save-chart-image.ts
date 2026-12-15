import EmbedFrameS from "metabase/embedding/theme.module.css";
import { isStorybookActive } from "metabase/env";
import { openImageBlobOnStorybook } from "metabase/utils/loki-utils";
import {
  canvasToBlob,
  resolveSvgVarPaint,
  restoreNestedSvgOverflow,
  runWithinExportGrant,
  waitForStylesheets,
} from "metabase/viz-core";

import {
  createBrandingElement,
  getBrandingConfig,
  getBrandingSize,
} from "./exports-branding-utils";

export const SAVING_DOM_IMAGE_CLASS = "saving-dom-image";
export const SAVING_DOM_IMAGE_HIDDEN_CLASS = "saving-dom-image-hidden";
// Marks a container that fills the chart and scrolls. The image shows all of
// its content, not only the part scrolled into view.
export const SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE = "data-saving-dom-image-scroll";

interface RenderOpts {
  selector: string;
  includeBranding: boolean;
}

type Opts = RenderOpts & {
  fileName: string;
};

interface ScrollContent {
  hiddenWidth: number;
  hiddenHeight: number;
  childHeights: number[];
}

interface Size {
  width: number;
  height: number;
}

export const measureScrollContent = (
  node: HTMLElement,
): ScrollContent | null => {
  const container = node.querySelector(
    `[${SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE}]`,
  );
  if (container === null) {
    return null;
  }
  const hiddenWidth = Math.max(
    container.scrollWidth - container.clientWidth,
    0,
  );
  const hiddenHeight = Math.max(
    container.scrollHeight - container.clientHeight,
    0,
  );
  if (hiddenWidth === 0 && hiddenHeight === 0) {
    return null;
  }
  return {
    hiddenWidth,
    hiddenHeight,
    childHeights: Array.from(
      container.children,
      (child) => child.getBoundingClientRect().height,
    ),
  };
};

export const showScrollContent = (
  node: HTMLElement,
  { width, height }: Size,
  { hiddenWidth, childHeights }: ScrollContent,
) => {
  // A chart that fills a flex container takes its size from its flex basis,
  // which would win over the size set here.
  node.style.flex = "none";
  if (hiddenWidth > 0) {
    node.style.width = `${width}px`;
  }
  node.style.height = `${height}px`;
  // The branding is placed below the chart's bottom edge. Once the chart is
  // taller than the ancestor that positions it, that edge has to be its own.
  if (getComputedStyle(node).position === "static") {
    node.style.position = "relative";
  }
  // A child sized by the container's height would grow with the container.
  node
    .querySelectorAll<HTMLElement>(`[${SAVING_DOM_IMAGE_SCROLL_ATTRIBUTE}] > *`)
    .forEach((child, index) => {
      child.style.flex = `0 0 ${childHeights[index]}px`;
    });
};

const renderChartCanvas = async ({
  selector,
  includeBranding,
}: RenderOpts): Promise<HTMLCanvasElement | null> => {
  const node = document.querySelector(selector);

  if (!node || !(node instanceof HTMLElement)) {
    return null;
  }

  const scrollContent = measureScrollContent(node);
  const nodeRect = node.getBoundingClientRect();
  const hiddenWidth = scrollContent?.hiddenWidth ?? 0;
  const contentWidth = nodeRect.width + hiddenWidth;
  const contentHeight = nodeRect.height + (scrollContent?.hiddenHeight ?? 0);

  const size = getBrandingSize(contentWidth);
  const brandingHeight = getBrandingConfig(size).h;
  const verticalOffset = includeBranding ? brandingHeight : 0;

  // Appending any element to the node does not automatically increase the canvas height.
  const canvasHeight = contentHeight + verticalOffset;

  // Ensure fonts are fully loaded before capturing, otherwise
  // html2canvas may render text with fallback fonts.
  await document.fonts.ready;

  const { default: html2canvas } = await import("html2canvas-pro");
  const canvas = await runWithinExportGrant(() =>
    html2canvas(node, {
      scale: 2,
      useCORS: true,
      cspNonce: window.MetabaseNonce,
      // The copy of the page can be narrower than the page, by a scrollbar.
      // Unless the chart is given a width, the image takes the copy's.
      width: hiddenWidth > 0 ? contentWidth : undefined,
      height: canvasHeight,
      onclone: async (doc: Document, node: HTMLElement) => {
        await waitForStylesheets(doc);

        node.classList.add(SAVING_DOM_IMAGE_CLASS);
        node.classList.add(EmbedFrameS.WithThemeBackground);

        node.style.borderRadius = "0px";
        node.style.border = "none";
        if (scrollContent !== null) {
          showScrollContent(
            node,
            { width: contentWidth, height: contentHeight },
            scrollContent,
          );
        }

        if (includeBranding) {
          const branding = createBrandingElement(size);
          /**
           * The DOM node that encapsulates the dashboard card is absolutely positioned.
           * That node is the container for the chart, and for the branding element.
           * Unless we sanitize the container, we have to position the branding content
           * appropriately, or it will not be visible.
           */
          branding.style.position = "absolute";
          branding.style.left = "0";
          branding.style.bottom = `-${brandingHeight}px`;
          branding.style.zIndex = "1000";

          node.appendChild(branding);
        }

        resolveSvgVarPaint(node);
        restoreNestedSvgOverflow(node);
      },
    }),
  );

  return canvas;
};

export const getChartImageBlob = async (
  opts: RenderOpts,
): Promise<Blob | null> => {
  const canvas = await renderChartCanvas(opts);
  if (!canvas) {
    return null;
  }
  return canvasToBlob(canvas);
};

export const saveChartImage = async ({ fileName, ...renderOpts }: Opts) => {
  const canvas = await renderChartCanvas(renderOpts);
  if (!canvas) {
    console.warn("No node found for selector", renderOpts.selector);
    return;
  }

  if (isStorybookActive) {
    // In storybook/loki we must wait for the blob and image to be ready
    // before the play function returns, otherwise the async callback may
    // be garbage-collected ("Promise was collected").
    const blob = await new Promise<Blob | null>((resolve) =>
      canvas.toBlob(resolve),
    );
    if (blob) {
      openImageBlobOnStorybook({ canvas, blob });
    }
  } else {
    canvas.toBlob((blob) => {
      if (blob) {
        const link = document.createElement("a");
        const url = URL.createObjectURL(blob);
        link.rel = "noopener";
        link.download = fileName;
        link.href = url;
        link.click();
        link.remove();
        setTimeout(() => URL.revokeObjectURL(url), 60_000);
      }
    });
  }
};
