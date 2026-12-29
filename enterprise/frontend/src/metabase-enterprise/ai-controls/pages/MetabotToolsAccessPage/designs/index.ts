import type { ComponentType } from "react";

import { TenantListDesign } from "./TenantListDesign";
import type { DesignProps } from "./types";

/**
 * The layouts of the Specific tenants tab, by the key that `?design=` in the URL takes. The first one is the default.
 * To add a layout, add a file and a line here.
 */
export const DESIGNS: Record<string, ComponentType<DesignProps>> = {
  list: TenantListDesign,
};
