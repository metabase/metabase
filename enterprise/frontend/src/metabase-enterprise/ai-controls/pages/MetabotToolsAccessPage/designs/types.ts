import type { ToolsAccessUrlState } from "../url-state";

type DesignUrlState = Pick<ToolsAccessUrlState, "tenant" | "query" | "page">;

/** The props of every layout of the Specific tenants tab. A layout ignores what it does not need. */
export type DesignProps = {
  urlState: DesignUrlState;
  patchUrlState: (
    patch: Partial<DesignUrlState>,
    /** `immediate` skips the delay that keeps typing out of the browser history. */
    options?: { immediate?: boolean },
  ) => void;
};
