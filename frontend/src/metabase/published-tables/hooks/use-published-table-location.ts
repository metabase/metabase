import { useLocation } from "metabase/router";

const TABS = ["fields", "segments", "measures", "dependencies"] as const;

export type PublishedTableTab = "overview" | (typeof TABS)[number];

/**
 * Where the page is: the table's own path (`/data/12-accounts`), the tab the
 * rest of the path names, and the query string to carry from tab to tab.
 */
export function usePublishedTableLocation() {
  const { pathname } = useLocation();
  const [, basePath = pathname, segment] =
    pathname.match(/^(\/data\/[^/]+)(?:\/([^/]+))?/) ?? [];
  const tab: PublishedTableTab =
    TABS.find((tab) => tab === segment) ?? "overview";

  return {
    basePath,
    tab,
    // PROTOTYPE: the variant picker keeps its choice in the query string
    // without telling the router, so links read it from the window.
    search: window.location.search,
  };
}
