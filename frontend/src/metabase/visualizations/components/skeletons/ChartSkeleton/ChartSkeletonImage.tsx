import cx from "classnames";
import { type ComponentPropsWithoutRef, useId } from "react";

import { Box, type BoxProps } from "metabase/ui";

import S from "./ChartSkeleton.module.css";

export type ChartSkeletonImageProps = BoxProps &
  Omit<ComponentPropsWithoutRef<"svg">, keyof BoxProps>;

/**
 * Draws its shapes like the other skeletons' bones, with the same shimmer
 * sweeping across them: a highlight masked by the shapes themselves.
 */
export const ChartSkeletonImage = ({
  className,
  children,
  ...props
}: ChartSkeletonImageProps) => {
  const id = useId();
  const gradientId = `chart-skeleton-shimmer-${id}`;
  const maskId = `chart-skeleton-shapes-${id}`;

  return (
    <Box
      component="svg"
      className={cx(S.image, className)}
      flex="1 1 0"
      xmlns="http://www.w3.org/2000/svg"
      {...props}
    >
      <defs>
        <linearGradient id={gradientId}>
          <stop offset="0.2" className={S.shimmerEdge} />
          <stop offset="0.5" className={S.shimmerPeak} />
          <stop offset="0.8" className={S.shimmerEdge} />
          <animateTransform
            attributeName="gradientTransform"
            type="translate"
            from="-1 0"
            to="1 0"
            dur="1.4s"
            repeatCount="indefinite"
          />
        </linearGradient>
        <mask id={maskId} className={S.mask}>
          {children}
        </mask>
      </defs>
      {children}
      <rect
        width="100%"
        height="100%"
        fill={`url(#${gradientId})`}
        mask={`url(#${maskId})`}
      />
    </Box>
  );
};
