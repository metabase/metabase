import { useContext } from "react";
import { t } from "ttag";

import {
  trackMeasureCreateStarted,
  trackSegmentCreateStarted,
} from "metabase/common/data-studio/analytics";
import {
  getUserCanWriteMeasures,
  getUserCanWriteSegments,
} from "metabase/common/data-studio/selectors";
import {
  EntityList,
  EntityListItem,
} from "metabase/data-studio/common/components/EntityList";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Outlet } from "metabase/router";
import { Card, Flex } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Table } from "metabase-types/api";

import {
  type PublishedTableTab,
  usePublishedTableLocation,
} from "../../hooks/use-published-table-location";

import { ConsumptionFieldsTab } from "./ConsumptionFieldsTab";
import { TableFieldsTab } from "./TableFieldsTab";
import { TabSetContext } from "./tab-set";

interface TabContentProps {
  table: Table;
  tab: Exclude<PublishedTableTab, "overview">;
}

/**
 * What the tabs other than Overview show. In the default set, each one is the
 * same tab of the table in Data Studio.
 */
export function TabContent({ table, tab }: TabContentProps) {
  const tabSet = useContext(TabSetContext);

  switch (tab) {
    case "fields":
      return tabSet === "consumption" ? (
        <ConsumptionFieldsTab table={table} />
      ) : (
        <TableFieldsTab table={table} />
      );
    case "segments":
      return <TableSegmentsTab table={table} />;
    case "measures":
      return <TableMeasuresTab table={table} />;
    case "dependencies":
      return <TableDependenciesTab table={table} />;
  }
}

// PROTOTYPE: segments and measures open in Data Studio, where their pages are.
function TableSegmentsTab({ table }: { table: Table }) {
  const canWriteSegments = useSelector((state) =>
    getUserCanWriteSegments(state, table.collection != null),
  );

  return (
    <Flex direction="column" flex={1}>
      <EntityList
        items={table.segments ?? []}
        title={t`Segments`}
        emptyState={{
          icon: "segment",
          title: t`No segments yet`,
          message: t`Create a segment to filter rows in this table.`,
        }}
        newButtonProps={
          canWriteSegments
            ? {
                label: t`New segment`,
                url: Urls.dataStudioPublishedTableSegmentNew(table.id),
                trackClickEvent: () =>
                  trackSegmentCreateStarted("data_studio_segments", table.id),
              }
            : undefined
        }
        renderItem={(segment) => (
          <EntityListItem
            key={segment.id}
            name={segment.name}
            description={segment.definition_description}
            icon="segment"
            href={Urls.dataStudioPublishedTableSegment(table.id, segment.id)}
          />
        )}
      />
    </Flex>
  );
}

function TableMeasuresTab({ table }: { table: Table }) {
  const canWriteMeasures = useSelector((state) =>
    getUserCanWriteMeasures(state, table.collection != null),
  );

  return (
    <Flex direction="column" flex={1}>
      <EntityList
        items={table.measures ?? []}
        title={t`Measures`}
        emptyState={{
          icon: "ruler",
          title: t`No measures yet`,
          message: t`Create a measure to define aggregations for this table.`,
        }}
        newButtonProps={
          canWriteMeasures
            ? {
                label: t`New measure`,
                url: Urls.dataStudioPublishedTableMeasureNew(table.id),
                trackClickEvent: () => trackMeasureCreateStarted(table.id),
              }
            : undefined
        }
        renderItem={(measure) => (
          <EntityListItem
            key={measure.id}
            name={measure.name}
            description={measure.definition_description}
            icon="ruler"
            href={Urls.dataStudioPublishedTableMeasure(table.id, measure.id)}
          />
        )}
      />
    </Flex>
  );
}

function TableDependenciesTab({ table }: { table: Table }) {
  const { basePath } = usePublishedTableLocation();

  return (
    <PLUGIN_DEPENDENCIES.DependencyGraphPageContext.Provider
      value={{
        baseUrl: `${basePath}/dependencies`,
        defaultEntry: { id: table.id, type: "table" },
      }}
    >
      <Card p={0} withBorder flex={1}>
        <Outlet />
      </Card>
    </PLUGIN_DEPENDENCIES.DependencyGraphPageContext.Provider>
  );
}
