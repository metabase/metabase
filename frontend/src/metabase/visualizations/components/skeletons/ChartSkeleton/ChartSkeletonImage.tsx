import { type ReactNode, useState } from "react";
import { renderToStaticMarkup } from "react-dom/server";

import type { BoxProps } from "metabase/ui";

import { ChartSkeletonShape } from "./ChartSkeletonShape";

type ChartSkeletonImageProps = BoxProps & {
  /** SVG shapes, in the units of `viewBox`. Only their coverage is used. */
  children: ReactNode;
  viewBox: string;
  preserveAspectRatio: string;
  /** What the shapes are filled with unless they say otherwise. */
  fill?: string;
};

/** Draws a chart skeleton from SVG shapes. */
export const ChartSkeletonImage = ({
  children,
  viewBox,
  preserveAspectRatio,
  fill,
  ...props
}: ChartSkeletonImageProps) => {
  // A skeleton's shapes never change, so they're only turned into an image once
  const [maskImage] = useState(() => {
    const svg = renderToStaticMarkup(
      <svg
        xmlns="http://www.w3.org/2000/svg"
        viewBox={viewBox}
        preserveAspectRatio={preserveAspectRatio}
        fill={fill}
      >
        {children}
      </svg>,
    );
    return `url("data:image/svg+xml,${encodeURIComponent(svg)}")`;
  });

  return <ChartSkeletonShape maskImage={maskImage} {...props} />;
};
