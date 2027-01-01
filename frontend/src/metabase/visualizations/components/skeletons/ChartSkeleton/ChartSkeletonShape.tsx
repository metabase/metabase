import cx from "classnames";

import { Box, type BoxProps, Skeleton } from "metabase/ui";

import S from "./ChartSkeleton.module.css";

type ChartSkeletonShapeProps = BoxProps & {
  /** A CSS image whose opaque parts are the chart's shapes. */
  maskImage: string;
  /** Stretches the image over the whole chart unless told otherwise. */
  maskSize?: "100% 100%" | "contain";
};

/**
 * A chart's shapes, cut out of the same `Skeleton` that every other bone is,
 * so that they have its color, its shimmer and its handling of reduced motion.
 */
export const ChartSkeletonShape = ({
  maskImage,
  maskSize = "100% 100%",
  className,
  ...props
}: ChartSkeletonShapeProps) => (
  <Box className={cx(S.root, className)} flex="1 1 0" {...props}>
    <Skeleton className={S.shape} radius={0} style={{ maskImage, maskSize }} />
  </Box>
);
