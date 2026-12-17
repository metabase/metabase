import { t } from "ttag";

import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";

import type { DependencyTests, Scope } from "./types";

type TestFiltersProps = {
  rows: DependencyTests[];
  scope: Scope;
  onScopeChange: (scope: Scope) => void;
};

export function TestFilters({ rows, scope, onScopeChange }: TestFiltersProps) {
  const scopes = {
    all: t`All dependencies`,
    direct: t`Direct`,
    upstream: t`Upstream`,
  };
  return (
    <PillTabNavigation
      tabs={(["all", "direct", "upstream"] as const)
        .filter(
          (value) =>
            value === "all" ||
            value === scope ||
            rows.some((row) => row.scope === value),
        )
        .map((value) => ({
          label: scopes[value],
          isSelected: scope === value,
          onClick: () => onScopeChange(value),
        }))}
    />
  );
}
