import { forwardRef } from "react";

import type { IconName } from "metabase-types/api/icon";

import {
  type IconComponent,
  StaticIcon,
  type StaticIconProps,
} from "./StaticIcon";

export function createStaticIcon(name: IconName, component: IconComponent) {
  return forwardRef<SVGSVGElement, Omit<StaticIconProps, "component" | "name">>(
    function NamedIcon(props, ref) {
      return (
        <StaticIcon {...props} ref={ref} name={name} component={component} />
      );
    },
  );
}
