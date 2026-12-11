import { useState } from "react";

import { Code, Stack } from "metabase/ui";

import { FilterBar } from "../components/FilterBar/FilterBar";
import { MOCK_ADAPTER, MOCK_TREES, type MockFilter } from "../test-utils";
import type { FilterTrees } from "../types";

export const FilterBarDevPage = () => {
  const [trees, setTrees] = useState<FilterTrees<MockFilter>>(MOCK_TREES);

  return (
    <Stack p="xl" gap="lg">
      <FilterBar
        defaultValue={MOCK_TREES}
        onChange={setTrees}
        adapter={MOCK_ADAPTER}
      />
      <Code block>{JSON.stringify(trees, null, 2)}</Code>
    </Stack>
  );
};
