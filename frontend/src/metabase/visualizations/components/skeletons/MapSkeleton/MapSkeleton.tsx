import type { JSX } from "react";

import mapImage from "assets/img/map.svg?url";
import { ChartSkeletonShape } from "metabase/visualizations/components/skeletons/ChartSkeleton/ChartSkeletonShape";

const MapSkeleton = (): JSX.Element => {
  return (
    <ChartSkeletonShape maskImage={`url("${mapImage}")`} maskSize="contain" />
  );
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default MapSkeleton;
