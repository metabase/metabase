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

interface Variant {
  name: string;
  Component: ComponentType<VariantProps>;
  /** The page has the Overview / Fields / Segments / … tabs. */
  hasTabs?: boolean;
}

// PROTOTYPE: each variant renders the whole page for a table. The first one is
// the chosen design. The rest are kept for the record, in the picker's menu.
const VARIANTS: Variant[] = [
  { name: "Chill crumb", Component: ChillCrumbVariant },
  { name: "Refined", Component: RefinedVariant, hasTabs: true },
  { name: "Side panel", Component: ListVariant, hasTabs: true },
  { name: "Focus", Component: FocusVariant, hasTabs: true },
  { name: "Pill headers", Component: PillHeadersVariant, hasTabs: true },
  { name: "Chill Mode", Component: ChillVariant },
  { name: "Chill tabs", Component: ChillTabsVariant },
];

const VARIANT_NAMES = VARIANTS.map((variant) => variant.name);

// PROTOTYPE: a second axis for the variants that have tabs: what the tabs
// other than Overview show.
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
  const {
    current: variantIndex,
    mountKey: variantKey,
    select: selectVariant,
  } = usePrototypeVariant(VARIANTS.length);
  const {
    current: tabSetIndex,
    mountKey: tabSetKey,
    select: selectTabSet,
  } = usePrototypeVariant(TAB_SETS.length, "tabs");
  const { Component, hasTabs = false } = VARIANTS[variantIndex];

  const pickerGroups = useMemo(() => {
    const groups: PickerGroup[] = [
      {
        names: VARIANT_NAMES,
        current: variantIndex,
        onSelect: selectVariant,
        menuFrom: 1,
        menuLabel: "Earlier variants",
      },
    ];
    // The tab sets change nothing on a page without tabs.
    if (hasTabs) {
      groups.push({
        names: TAB_SET_NAMES,
        current: tabSetIndex,
        onSelect: selectTabSet,
        cycleKey: "t",
      });
    }
    return groups;
  }, [variantIndex, selectVariant, tabSetIndex, selectTabSet, hasTabs]);

  return (
    <>
      {isLoading || error != null || table == null ? (
        <Center h="100%">
          <LoadingAndErrorWrapper loading={isLoading} error={error} />
        </Center>
      ) : (
        <TabSetContext.Provider value={TAB_SETS[tabSetIndex].tabSet}>
          <Component
            key={`${variantKey}-${tabSetKey}`}
            table={table}
            tab={tab}
          />
        </TabSetContext.Provider>
      )}
      <PrototypePicker groups={pickerGroups} />
    </>
  );
}
