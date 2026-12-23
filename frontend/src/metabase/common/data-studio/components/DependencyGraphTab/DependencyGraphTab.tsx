import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { Card } from "metabase/ui";
import type { DependencyEntry } from "metabase-types/api";

type DependencyGraphTabProps = {
  /** The URL of the tab, under which the graph navigates. */
  baseUrl: string;
  /** Where the graph starts. */
  entry: DependencyEntry;
};

/** The Dependencies tab of a page: the dependency graph, starting at `entry`. */
export function DependencyGraphTab({
  baseUrl,
  entry,
}: DependencyGraphTabProps) {
  return (
    <PLUGIN_DEPENDENCIES.DependencyGraphPageContext.Provider
      value={{ baseUrl, defaultEntry: entry }}
    >
      <Card p={0} withBorder flex={1}>
        <PLUGIN_DEPENDENCIES.DependencyGraphPage />
      </Card>
    </PLUGIN_DEPENDENCIES.DependencyGraphPageContext.Provider>
  );
}
