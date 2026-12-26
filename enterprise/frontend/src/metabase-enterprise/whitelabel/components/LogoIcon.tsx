import cx from "classnames";
import DOMPurify from "dompurify";
import { type CSSProperties, useEffect, useRef } from "react";

import CS from "metabase/css/core/index.css";
import { useSelector } from "metabase/redux";
import { parseDataUri } from "metabase/utils/data-url";
import {
  getIsDefaultMetabaseLogo,
  getLogoUrl,
} from "metabase-enterprise/settings/selectors";

const DEFAULT_HEIGHT = 32;

/**
 * Parses SVG markup into the first `<svg>` element, with scripts, event handlers,
 * `<foreignObject>` and other non-SVG content removed. Returns `null` if the
 * markup has no `<svg>` element.
 */
function parseSanitizedSvg(markup: string): SVGSVGElement | null {
  const fragment = DOMPurify.sanitize(markup, {
    USE_PROFILES: { svg: true, svgFilters: true },
    // Design tools export logos that reuse shapes and bitmaps through `<use>`,
    // so keep it, but only for references to elements inside the same document.
    ADD_TAGS: ["use"],
    RETURN_DOM_FRAGMENT: true,
  });
  if (!fragment) {
    return null;
  }
  fragment.querySelectorAll("use").forEach((use) => {
    if (!isLocalReference(use)) {
      use.remove();
    }
  });
  return fragment.querySelector("svg");
}

function isLocalReference(use: SVGUseElement): boolean {
  return Array.from(use.attributes).every(
    ({ name, value }) =>
      !/(^|:)href$/i.test(name) || value.trim().startsWith("#"),
  );
}

type LogoIconProps = {
  width?: number;
  height?: number;
  size?: number;
  dark?: boolean;
  className?: string;
  style?: CSSProperties;
};

export function LogoIcon({
  dark,
  className,
  style = {},
  width,
  height = DEFAULT_HEIGHT,
  size,
}: LogoIconProps) {
  const url = useSelector(getLogoUrl);
  const isDefaultMetabaseLogo = useSelector(getIsDefaultMetabaseLogo);
  const containerRef = useRef<HTMLSpanElement>(null);

  // Keep the latest sizing available to the load effect without making it a
  // dependency, so the image only reloads when the URL changes.
  const sizingRef = useRef({ width, height, size });
  sizingRef.current = { width, height, size };

  useEffect(() => {
    const container = containerRef.current;
    if (!container || !url) {
      return;
    }

    const controller = new AbortController();

    const applySize = (element: SVGSVGElement | HTMLImageElement) => {
      const { width, height, size } = sizingRef.current;
      const resolvedWidth = width || size;
      const resolvedHeight = height || size;
      if (resolvedWidth) {
        element.setAttribute("width", String(resolvedWidth));
      } else {
        element.removeAttribute("width");
      }
      if (resolvedHeight) {
        element.setAttribute("height", String(resolvedHeight));
      } else {
        element.removeAttribute("height");
      }
      element.style.maxWidth = "100%";
      element.style.maxHeight = "32px";
      element.style.minHeight = "100%";
      element.style.height = "auto";
    };

    const renderImgFallback = () => {
      container.replaceChildren();
      const img = document.createElement("img");
      img.src = url;
      applySize(img);
      container.appendChild(img);
    };

    const renderSvg = (markup: string) => {
      const svg = parseSanitizedSvg(markup);
      if (svg) {
        svg.setAttribute("fill", "currentcolor");
        applySize(svg);
        container.replaceChildren(svg);
      } else {
        renderImgFallback();
      }
    };

    const loadImage = async () => {
      container.replaceChildren();

      const parsed = parseDataUri(url);
      if (parsed) {
        if (parsed.mimeType === "image/svg+xml") {
          renderSvg(parsed.data);
        } else {
          renderImgFallback();
        }
        return;
      }

      try {
        const response = await fetch(url, { signal: controller.signal });
        if (!response.ok) {
          renderImgFallback();
          return;
        }

        renderSvg(await response.text());
      } catch (error) {
        // Unjustified type cast. FIXME
        if ((error as Error).name !== "AbortError") {
          renderImgFallback();
        }
      }
    };

    loadImage();

    return () => controller.abort();
  }, [url]);

  return (
    <span
      ref={containerRef}
      className={cx(
        "Icon",
        CS.textCentered,
        // If using the Metabase logo, use the non-whitelabeled Metabase brand color.
        {
          [isDefaultMetabaseLogo ? CS.textMetabaseBrand : CS.textBrand]: !dark,
        },
        { [CS.textWhite]: dark },
        className,
      )}
      style={{
        ...style,
        height: style.height || height || "32px",
      }}
      data-testid="main-logo"
    />
  );
}
