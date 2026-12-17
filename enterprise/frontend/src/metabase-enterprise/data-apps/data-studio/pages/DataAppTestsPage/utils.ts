import { msgid, ngettext, t } from "ttag";

import type { TestResultOutcome } from "metabase/ui";
import * as Urls from "metabase/urls";
import { getDataTestTypeDefinition } from "metabase-enterprise/data-testing/test-types";
import { getTableItemTestUrlOutsideSubject } from "metabase-enterprise/data-testing/test-types/table-item";
import type { DataTestByType } from "metabase-enterprise/data-testing/types";
import { formatDataTestRunStatus } from "metabase-enterprise/data-testing/utils";
import {
  getDependencyGroupTypeInfo,
  getNodeIcon,
  getNodeIconWithType,
  getNodeId,
  getNodeLabel,
  getNodeTypeInfo,
} from "metabase-enterprise/dependencies/utils";
import type {
  CollectionItem,
  DataApp,
  DataTestType,
  DependencyGraph,
} from "metabase-types/api";
import { isDataTestType } from "metabase-types/guards";

import type {
  Dependency,
  DependencyTests,
  SavedTest,
  TestStatus,
} from "./types";

export function getDependencies(
  app: DataApp,
  items: CollectionItem[],
  graph?: DependencyGraph,
) {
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
      scope: "direct",
      icon: getNodeIconWithType(type, cardType, item.display),
      label: getDependencyGroupTypeInfo(type === "action" ? "action" : cardType)
        .label,
    });
  }
  const direct = new Set(
    graph?.edges
      .filter(
        (edge) =>
          edge.from_entity_type === "data-app" &&
          edge.from_entity_id === app.id,
      )
      .map((edge) => getNodeId(edge.to_entity_id, edge.to_entity_type)),
  );
  for (const node of graph?.nodes ?? []) {
    if (node.type === "data-app" && node.id === app.id) {
      continue;
    }
    const key = getNodeId(node.id, node.type);
    const existing = dependencies.get(key);
    if (node.type === "action" && node.data.type === "implicit" && existing) {
      existing.implicitAction = true;
    }
    if (!existing) {
      dependencies.set(key, {
        id: node.id,
        type: node.type,
        name: getNodeLabel(node),
        icon: getNodeIcon(node),
        label: getNodeTypeInfo(node).label,
        implicitAction: node.type === "action" && node.data.type === "implicit",
        scope: direct.has(key) ? "direct" : "upstream",
      });
    }
  }
  return [...dependencies.values()].sort((a, b) =>
    a.name.localeCompare(b.name),
  );
}

function getTestUrl(test: DataTestByType[DataTestType]) {
  if ("card_id" in test) {
    return Urls.dataStudioMetricTest(test.card_id, test.id);
  }
  if ("action_id" in test) {
    return Urls.dataStudioActionTest(test.action_id, test.id);
  }
  if ("transform_id" in test) {
    return Urls.transformTest(test.transform_id, test.id);
  }
  return "segment_id" in test
    ? getTableItemTestUrlOutsideSubject(
        "segment",
        test.table,
        test.segment_id,
        test.id,
      )
    : getTableItemTestUrlOutsideSubject(
        "measure",
        test.table,
        test.measure_id,
        test.id,
      );
}

type Catalogs = { [K in DataTestType]: DataTestByType[K][] | undefined };

export function getDependencyTests(
  dependencies: Dependency[],
  catalogs: Catalogs,
): DependencyTests[] {
  const bySubject = new Map<string, SavedTest[]>();
  const subjects = new Set(
    dependencies.map(({ id, type }) => getNodeId(id, type)),
  );
  function indexTests<K extends DataTestType>(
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
      const url = getTestUrl(test);
      const group = bySubject.get(key) ?? [];
      group.push({
        type,
        id: test.id,
        name: test.name,
        url,
        run: matches ? run : null,
        canRun:
          matches &&
          !!url &&
          type !== "action" &&
          type !== "transform" &&
          test.database_refusal == null &&
          test.can_run &&
          run?.status !== "started",
      });
      bySubject.set(key, group);
    }
  }
  indexTests("card", catalogs.card);
  indexTests("action", catalogs.action);
  indexTests("transform", catalogs.transform);
  indexTests("measure", catalogs.measure);
  indexTests("segment", catalogs.segment);

  return dependencies.map((dependency) => {
    const { id, type } = dependency;
    const tests = bySubject.get(getNodeId(id, type)) ?? [];
    if (tests.length) {
      return { ...dependency, tests };
    }
    if (!isDataTestType(type) || dependency.implicitAction) {
      return { ...dependency, tests, emptyStatus: "unsupported" };
    }
    return {
      ...dependency,
      tests,
      emptyStatus: catalogs[type] ? "untested" : "unavailable",
    };
  });
}

export function formatStatus(status: TestStatus) {
  switch (status) {
    case "none":
      return t`No result`;
    case "unsupported":
      return t`Unsupported`;
    case "unavailable":
      return t`Unavailable`;
    case "untested":
      return t`Untested`;
    default:
      return formatDataTestRunStatus(status);
  }
}

export function countTests(count: number) {
  return ngettext(msgid`${count} test`, `${count} tests`, count);
}

export function isActiveTest(test: SavedTest, active?: SavedTest) {
  return active?.type === test.type && active.id === test.id;
}

export function getTestStatus(test: SavedTest, active?: SavedTest) {
  return isActiveTest(test, active) ? "started" : (test.run?.status ?? "none");
}

export function getOutcome(
  test: SavedTest,
  active?: SavedTest,
): TestResultOutcome {
  const status = getTestStatus(test, active);
  switch (status) {
    case "started":
      return "running";
    case "timeout":
      return "error";
    default:
      return status;
  }
}

export function getLatestRunTime(tests: SavedTest[]) {
  let latest: string | undefined;
  for (const { run } of tests) {
    if (
      run &&
      Number.isFinite(Date.parse(run.start_time)) &&
      (!latest || Date.parse(run.start_time) > Date.parse(latest))
    ) {
      latest = run.start_time;
    }
  }
  return latest;
}
