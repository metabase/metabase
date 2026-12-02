import { type ComponentType, useMemo } from "react";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useLoadTableWithMetadata } from "metabase/common/data-studio/hooks/use-load-table-with-metadata/use-load-table-with-metadata";
import { useParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Table } from "metabase-types/api";

import {
  type PickerGroup,
  PrototypePicker,
  usePrototypeVariant,
} from "../../components/PrototypePicker/PrototypePicker";
import {
  type TabSet,
  TabSetContext,
} from "../../components/TabContent/tab-set";
import {
  type PublishedTableTab,
  usePublishedTableLocation,
} from "../../hooks/use-published-table-location";
import { ChillCrumbVariant } from "../../variants/ChillCrumbVariant/ChillCrumbVariant";
import { ChillTabsVariant } from "../../variants/ChillTabsVariant/ChillTabsVariant";
import { ChillVariant } from "../../variants/ChillVariant/ChillVariant";
import { FocusVariant } from "../../variants/FocusVariant/FocusVariant";
import { ListVariant } from "../../variants/ListVariant/ListVariant";
import { PillHeadersVariant } from "../../variants/PillHeadersVariant/PillHeadersVariant";
import { RefinedVariant } from "../../variants/RefinedVariant/RefinedVariant";

export interface VariantProps {
  table: Table;
  tab: PublishedTableTab;
}

// PROTOTYPE: each variant renders the whole page for a table. Add one here
// and it shows up in the picker.
const VARIANTS: { name: string; Component: ComponentType<VariantProps> }[] = [
  { name: "Refined", Component: RefinedVariant },
  { name: "Side panel", Component: ListVariant },
  { name: "Focus", Component: FocusVariant },
  { name: "Pill headers", Component: PillHeadersVariant },
  { name: "Chill Mode", Component: ChillVariant },
  { name: "Chill tabs", Component: ChillTabsVariant },
  { name: "Chill crumb", Component: ChillCrumbVariant },
];

const VARIANT_NAMES = VARIANTS.map((variant) => variant.name);

// PROTOTYPE: a second axis, independent of the first: what the tabs other
// than Overview show.
const TAB_SETS: { name: string; tabSet: TabSet }[] = [
  { name: "Default tabs", tabSet: "default" },
  { name: "Consumption tabs", tabSet: "consumption" },
];

const TAB_SET_NAMES = TAB_SETS.map((tabSet) => tabSet.name);

export function PublishedTablePage() {
  const { tableId: tableSlug } = useParams<{ tableId: string }>();
  const { tab } = usePublishedTableLocation();
  const tableId = Urls.extractEntityId(tableSlug);
  const { table, isLoading, error } = useLoadTableWithMetadata(tableId);
  const variant = usePrototypeVariant(VARIANTS.length);
  const tabSet = usePrototypeVariant(TAB_SETS.length, "tabs");
  const { Component } = VARIANTS[variant.current];

  const pickerGroups: PickerGroup[] = useMemo(
    () => [
      {
        names: VARIANT_NAMES,
        current: variant.current,
        onSelect: variant.select,
      },
      {
        names: TAB_SET_NAMES,
        current: tabSet.current,
        onSelect: tabSet.select,
        cycleKey: "t",
      },
    ],
    [variant.current, variant.select, tabSet.current, tabSet.select],
  );

  return (
    <>
      {isLoading || error != null || table == null ? (
        <Center h="100%">
          <LoadingAndErrorWrapper loading={isLoading} error={error} />
        </Center>
      ) : (
        <TabSetContext.Provider value={TAB_SETS[tabSet.current].tabSet}>
          <Component
            key={`${variant.mountKey}-${tabSet.mountKey}`}
            table={table}
            tab={tab}
          />
        </TabSetContext.Provider>
      )}
      <PrototypePicker groups={pickerGroups} />
    </>
  );
}
