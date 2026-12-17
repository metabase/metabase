import { msgid, ngettext } from "ttag";

import type { TestResultOutcome } from "metabase/ui";
import { getDataTestTypeDefinition } from "metabase-enterprise/data-testing/test-types";
import type { DataTestByType } from "metabase-enterprise/data-testing/types";
import {
  getDependencyGroupTypeInfo,
  getNodeIconWithType,
  getNodeId,
} from "metabase-enterprise/dependencies/utils";
import type { CollectionItem } from "metabase-types/api";

import type { Dependency, DependencyTests, SavedTest } from "./types";

export function getDependencies(items: CollectionItem[]) {
  const dependencies = new Map<string, Dependency>();
  for (const item of items) {
    if (
      item.archived ||
      !["card", "action", "dataset", "metric"].includes(item.model)
    ) {
      continue;
    }
    const type = item.model === "action" ? "action" : "card";
    const cardType =
      item.model === "dataset" || item.type === "model"
        ? "model"
        : item.model === "metric" || item.type === "metric"
          ? "metric"
          : "question";
    dependencies.set(getNodeId(item.id, type), {
      type,
      id: item.id,
      name: item.name,
      icon: getNodeIconWithType(type, cardType, item.display),
      label: getDependencyGroupTypeInfo(type === "action" ? "action" : cardType)
        .label,
    });
  }
  return [...dependencies.values()].sort((a, b) =>
    a.name.localeCompare(b.name),
  );
}

type Catalogs = { [K in Dependency["type"]]: DataTestByType[K][] | undefined };

export function getDependencyTests(
  dependencies: Dependency[],
  catalogs: Catalogs,
): DependencyTests[] {
  const bySubject = new Map<string, SavedTest[]>();
  const subjects = new Set(
    dependencies.map(({ id, type }) => getNodeId(id, type)),
  );
  function indexTests<K extends Dependency["type"]>(
    type: K,
    tests: DataTestByType[K][] | undefined,
  ) {
    const definition = getDataTestTypeDefinition(type);
    const seen = new Set<number>();
    for (const test of tests ?? []) {
      const key = getNodeId(definition.getSubjectId(test), type);
      if (!subjects.has(key) || seen.has(test.id)) {
        continue;
      }
      seen.add(test.id);
      const run = test.last_run;
      const matches =
        run === null || (run.test_type === type && run.test_id === test.id);
      const group = bySubject.get(key) ?? [];
      group.push({
        type,
        id: test.id,
        name: test.name,
        run: matches ? run : null,
      });
      bySubject.set(key, group);
    }
  }
  indexTests("card", catalogs.card);
  indexTests("action", catalogs.action);

  return dependencies.map((dependency) => ({
    ...dependency,
    tests: bySubject.get(getNodeId(dependency.id, dependency.type)) ?? [],
  }));
}

export function countTests(count: number) {
  return ngettext(msgid`${count} test`, `${count} tests`, count);
}

export function getOutcome(test: SavedTest): TestResultOutcome {
  const status = test.run?.status ?? "none";
  switch (status) {
    case "started":
      return "running";
    case "timeout":
      return "error";
    default:
      return status;
  }
}
