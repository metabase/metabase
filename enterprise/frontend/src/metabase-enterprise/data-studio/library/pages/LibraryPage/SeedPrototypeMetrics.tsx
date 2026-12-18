import { useEffect, useRef } from "react";

import {
  skipToken,
  useCreateCardMutation,
  useCreateMeasureMutation,
  useListCardsQuery,
  useListDatabasesQuery,
  useListMeasuresQuery,
  useListTablesQuery,
} from "metabase/api";
import { useMetadataProvider } from "metabase/metadata-store";
import {
  LoadTable,
  buildBaseMetric,
  buildDefinition,
} from "metabase/prototypes/metrics/explorer_v3/MissingMeasures";
import { MEASURE_COLUMNS } from "metabase/prototypes/metrics/explorer_v3/catalog";
import {
  BASE_METRICS,
  EXAMPLES,
  LIBRARY_METRICS,
  MEASURE_TABLES,
  measuresOf,
} from "metabase/prototypes/metrics/explorer_v3/examples";
import { useCreateLibraryMutation } from "metabase-enterprise/api";
import type { CollectionId } from "metabase-types/api";

const MEASURE_NAMES = Object.keys(MEASURE_TABLES);

type SeedPrototypeMetricsProps = {
  hasLibrary: boolean;
  isLoadingLibrary: boolean;
  metricCollectionId: CollectionId | undefined;
};

/**
 * Prototype only: on an instance without the V5 example metrics (like a PR environment),
 * creates the Library, the Sample Database measures and one metric per V5
 * example, so the prototypes have something to open.
 */
export function SeedPrototypeMetrics({
  hasLibrary,
  isLoadingLibrary,
  metricCollectionId,
}: SeedPrototypeMetricsProps) {
  const { data: databases } = useListDatabasesQuery();
  const sample = databases?.data.find((database) => database.is_sample);
  const { data: tables = [] } = useListTablesQuery(
    sample ? { dbId: sample.id } : skipToken,
  );
  const provider = useMetadataProvider(sample?.id ?? null);
  const { data: measures } = useListMeasuresQuery();
  const { data: cards } = useListCardsQuery({ f: "all" });
  const [createLibrary] = useCreateLibraryMutation();
  const [createMeasure] = useCreateMeasureMutation();
  const [createCard] = useCreateCardMutation();
  const hasStarted = useRef(false);
  const hasSeededLibraryMetrics = useRef(false);
  const hasCreatedLibrary = useRef(false);

  const tableOf = (measureName: string) =>
    tables.find(
      (table) =>
        table.db_id === sample?.id &&
        table.display_name === MEASURE_TABLES[measureName],
    );
  const tableNamed = (name: string) =>
    tables.find(
      (table) => table.db_id === sample?.id && table.display_name === name,
    );
  const neededTables = [
    ...new Set([
      ...MEASURE_NAMES.flatMap((name) => tableOf(name) ?? []),
      ...BASE_METRICS.flatMap(({ table }) => tableNamed(table) ?? []),
    ]),
  ];
  const baseQueries = new Map(
    BASE_METRICS.map((spec) => {
      const table = tableNamed(spec.table);
      return [spec.name, table ? buildBaseMetric(provider, table, spec) : null];
    }),
  );
  const areBaseQueriesReady = [...baseQueries.values()].every(
    (query) => query != null,
  );
  const definitions = new Map(
    MEASURE_NAMES.map((name) => {
      const table = tableOf(name);
      return [
        name,
        table ? buildDefinition(provider, table, MEASURE_COLUMNS[name]) : null,
      ];
    }),
  );
  const isReady = [...definitions.values()].every(
    (definition) => definition != null,
  );
  // Not "any metric": new instances ship sample metrics outside the Library.
  const hasMetrics =
    cards?.some(
      (card) =>
        card.type === "metric" &&
        !card.archived &&
        EXAMPLES.some(({ name }) => name === card.name),
    ) ?? true;

  useEffect(() => {
    if (!hasLibrary && !isLoadingLibrary && !hasCreatedLibrary.current) {
      hasCreatedLibrary.current = true;
      createLibrary();
    }
  }, [hasLibrary, isLoadingLibrary, createLibrary]);

  useEffect(() => {
    const canSeed =
      isReady &&
      !hasMetrics &&
      measures != null &&
      metricCollectionId != null &&
      !hasStarted.current;
    if (!canSeed) {
      return;
    }
    hasStarted.current = true;

    const seed = async () => {
      const missing = MEASURE_NAMES.filter(
        (name) => !measures.some((m) => m.name === name && !m.archived),
      );
      for (const name of missing) {
        const definition = definitions.get(name);
        if (definition) {
          await createMeasure({ name, definition });
        }
      }
      for (const example of EXAMPLES) {
        const definition = definitions.get(measuresOf(example)[0]);
        if (definition) {
          await createCard({
            name: example.name,
            type: "metric",
            dataset_query: definition,
            display: "scalar",
            visualization_settings: {},
            collection_id: metricCollectionId,
          });
        }
      }
    };
    seed();
  });

  // Metrics made of other metrics: added by name when missing, so instances
  // seeded before them get them too.
  useEffect(() => {
    const canSeed =
      areBaseQueriesReady &&
      cards != null &&
      metricCollectionId != null &&
      !hasSeededLibraryMetrics.current;
    if (!canSeed) {
      return;
    }
    hasSeededLibraryMetrics.current = true;
    const isMissing = (name: string) =>
      !cards.some(
        (card) =>
          card.type === "metric" && !card.archived && card.name === name,
      );
    const seed = async () => {
      const specs = [
        ...BASE_METRICS.map(({ name }) => ({ name, query: name })),
        ...LIBRARY_METRICS.map(({ name, formula }) => ({
          name,
          query: String(formula[0]),
        })),
      ];
      for (const { name, query } of specs.filter(({ name }) =>
        isMissing(name),
      )) {
        const datasetQuery = baseQueries.get(query);
        if (datasetQuery) {
          await createCard({
            name,
            type: "metric",
            dataset_query: datasetQuery,
            display: "line",
            visualization_settings: {},
            collection_id: metricCollectionId,
          });
        }
      }
    };
    seed();
  });

  return (
    <>
      {neededTables.map((table) => (
        <LoadTable key={table.id} id={table.id} />
      ))}
    </>
  );
}
