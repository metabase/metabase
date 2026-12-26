import querystring from "querystring";

import _ from "underscore";

import { serializeCardForUrl } from "metabase/common/utils/card";
import type { DraftQuestionBuilder } from "metabase/metadata-store";
import type { DatasetEditorTab, QueryBuilderMode } from "metabase/redux/store";
import type { Location } from "metabase/router";
import * as Urls from "metabase/urls";
import { deepMerge } from "metabase/utils/deep-merge";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type {
  Card,
  DatasetColumn,
  Field,
  NormalizedField,
  OverridableColumnProperty,
} from "metabase-types/api";

interface GetPathNameFromQueryBuilderModeOptions {
  pathname: string;
  queryBuilderMode: QueryBuilderMode;
  datasetEditorTab?: DatasetEditorTab;
}
export function getPathNameFromQueryBuilderMode({
  pathname,
  queryBuilderMode,
  datasetEditorTab = "query",
}: GetPathNameFromQueryBuilderModeOptions) {
  if (queryBuilderMode === "view") {
    return pathname;
  }
  if (queryBuilderMode === "dataset") {
    return `${pathname}/${datasetEditorTab}`;
  }
  return `${pathname}/${queryBuilderMode}`;
}

export function getCurrentQueryParams() {
  const search =
    window.location.search.charAt(0) === "?"
      ? window.location.search.slice(1)
      : window.location.search;
  return querystring.parse(search);
}

type QueryParams = ReturnType<typeof getCurrentQueryParams>;
export function getURLForCardState(
  { card }: { card: Card },
  dirty: boolean,
  query: QueryParams = {},
  objectId: string,
) {
  const options: Urls.CardUrlBuilderParams = {
    hash:
      card && dirty
        ? serializeCardForUrl(card, {
            includeOriginalCardId: true,
            includeDatasetQuery: true,
            includeDisplayIsLocked: true,
          })
        : "",
    query,
  };
  const isAdHocQuestion = !card.id;
  if (objectId != null) {
    if (isAdHocQuestion) {
      // Unjustified type cast. FIXME
      (options.query as QueryParams).objectId = objectId;
    } else {
      options.objectId = objectId;
    }
  }
  return Urls.card(card, options);
}

/**
 * The clean `/table/:slug` URL (e.g. /table/2-orders) for a question that is
 * still the pristine, unmodified default view of a table — otherwise `null`.
 *
 * This is what lets the QB show the canonical table URL on entry and fall back
 * to the `/question#<hash>` form (via {@link getURLForCardState}) the moment the
 * question is edited away from the table's default.
 */
export function getTableUrlForPristineQuestion(
  question: Question,
  buildDraftQuestion: DraftQuestionBuilder,
): string | null {
  if (question.isSaved()) {
    return null;
  }

  const query = question.query();
  const { isNative } = Lib.queryDisplayInfo(query);
  if (isNative || Lib.stageCount(query) !== 1) {
    return null;
  }

  const sourceTableId = Lib.primarySourceTableId(query);
  if (sourceTableId == null) {
    return null;
  }

  const tableMetadata = Lib.tableMetadata(query, sourceTableId);
  if (!tableMetadata) {
    return null;
  }

  const card = question.card();
  const defaultCard = buildDraftQuestion({
    DEPRECATED_RAW_MBQL_databaseId: Lib.databaseID(query) ?? undefined,
    DEPRECATED_RAW_MBQL_tableId: sourceTableId,
  })
    .setDefaultDisplay()
    .card();
  const isPristine =
    Lib.areQueriesEqual(card.dataset_query, defaultCard.dataset_query) &&
    card.display === defaultCard.display &&
    _.isEmpty(card.visualization_settings) &&
    question.parameters().length === 0;

  return isPristine
    ? Urls.table({
        id: sourceTableId,
        name: Lib.displayInfo(query, -1, tableMetadata).displayName,
      })
    : null;
}

export const isNavigationAllowed = ({
  destination,
  question,
  isNewQuestion,
}: {
  destination: Location | undefined;
  question: Question | undefined;
  isNewQuestion: boolean;
}) => {
  /**
   * If there is no "question" there is no reason to prevent navigation.
   * If there is no "destination" then it's beforeunload event, which is
   * handled by useBeforeUnload hook - no reason to duplicate its work.
   */
  if (!question || !destination) {
    return true;
  }

  const { hash, pathname } = destination;

  const { isNative } = Lib.queryDisplayInfo(question.query());
  const validSlugs = [question.id(), question.slug()]
    .filter(Boolean)
    .map(String);

  if (question.type() === "model") {
    const isRunningModel = pathname === "/model" && hash.length > 0;
    const allowedPathnames = isNewQuestion
      ? ["/model/query", "/model/columns", "/model/metadata"]
      : validSlugs.flatMap((slug) => [
          `/model/${slug}/query`,
          `/model/${slug}/columns`,
          `/model/${slug}/notebook`,
          `/model/${slug}/metadata`,
        ]);

    return isRunningModel || allowedPathnames.includes(pathname);
  }

  if (question.type() === "metric") {
    const isRunningMetric = pathname === "/metric" && hash.length > 0;
    const allowedPathnames = isNewQuestion
      ? ["/metric/query"]
      : validSlugs.flatMap((slug) => [
          `/metric/${slug}/query`,
          `/metric/${slug}/notebook`,
        ]);

    return isRunningMetric || allowedPathnames.includes(pathname);
  }

  if (isNative) {
    const allowedPathnames = [
      ...validSlugs.map((slug) => `/question/${slug}`),
      "/question",
    ];
    const isRunningQuestion =
      allowedPathnames.includes(pathname) && hash.length > 0;

    return isRunningQuestion;
  }

  /**
   * New structured questions will be handled in
   * https://github.com/metabase/metabase/issues/34686
   */
  if (!isNewQuestion) {
    const isRunningQuestion =
      ["/question", "/question/notebook"].includes(pathname) && hash.length > 0;
    const allowedPathnames = validSlugs.flatMap((slug) => [
      `/question/${slug}`,
      `/question/${slug}/notebook`,
    ]);

    return isRunningQuestion || allowedPathnames.includes(pathname);
  }

  return true;
};

const WRITABLE_MBQL_COLUMN_PROPERTIES: OverridableColumnProperty[] = [
  "display_name",
  "description",
  "semantic_type",
  "fk_target_field_id",
  "visibility_type",
  "settings",
];

const WRITABLE_NATIVE_COLUMN_PROPERTIES: OverridableColumnProperty[] = [
  "id",
  ...WRITABLE_MBQL_COLUMN_PROPERTIES,
];

const getWritableColumnPropertyNames = (isNative: boolean) =>
  isNative
    ? WRITABLE_NATIVE_COLUMN_PROPERTIES
    : WRITABLE_MBQL_COLUMN_PROPERTIES;

export function getWritableColumnProperties(
  column: DatasetColumn | NormalizedField | Field,
  isNative: boolean,
) {
  return _.pick(column, getWritableColumnPropertyNames(isNative));
}

const isCleared = (value: unknown): boolean =>
  value == null ||
  value === "" ||
  (_.isObject(value) && Object.values(value).every(isCleared));

/**
 * Returns the properties that a model column overrides once `changes` are
 * applied: a changed property is added, and a cleared one is removed.
 * `settings` is cleared once none of the overridden settings has a value.
 * `storedColumn` is the column that the model has saved. Without one the
 * column is new and overrides nothing. Returns `undefined` for a saved column
 * that has no list, and so overrides everything, unless a property is cleared.
 */
export function getOverriddenProperties({
  storedColumn,
  changes = {},
  isNative,
}: {
  storedColumn:
    | Pick<DatasetColumn, "overridden_properties" | "settings">
    | undefined;
  changes?: Partial<Pick<Field, OverridableColumnProperty>>;
  isNative: boolean;
}): OverridableColumnProperty[] | undefined {
  const writableProperties = getWritableColumnPropertyNames(isNative);
  const overridden = storedColumn ? storedColumn.overridden_properties : [];
  const overriddenSettings =
    !overridden || overridden.includes("settings")
      ? storedColumn?.settings
      : undefined;
  const newValues = {
    ...changes,
    settings: { ...overriddenSettings, ...changes.settings },
  };
  const [cleared, changed] = _.partition(
    writableProperties.filter((property) => property in changes),
    (property) => isCleared(newValues[property]),
  );
  if (!overridden && cleared.length === 0) {
    return undefined;
  }
  return _.difference(
    _.union(overridden ?? writableProperties, changed),
    cleared,
  );
}

/** Whether the user overrode a property of a column of the model being edited. */
export function isPropertyOverridden(
  column: Pick<DatasetColumn, "overridden_properties">,
  property: OverridableColumnProperty,
): boolean {
  return column.overridden_properties?.includes(property) ?? true;
}

/**
 * Returns what to apply to a query result column of the model being edited:
 * what its saved column overrides, then the unsaved `changes`. A property that
 * the changes clear gets back the value of the result column. When the result
 * columns don't have the original values, as `hasOriginalValues` says, the
 * display name becomes the column name and other properties become empty.
 */
export function getModelColumnChanges({
  storedColumn,
  changes = {},
  isNative,
  hasOriginalValues,
}: {
  storedColumn: DatasetColumn | undefined;
  changes: Partial<Field> | undefined;
  isNative: boolean;
  hasOriginalValues: boolean;
}) {
  const storedProperties = storedColumn
    ? getWritableColumnProperties(storedColumn, isNative)
    : {};
  const overriddenProperties = getOverriddenProperties({
    storedColumn,
    changes,
    isNative,
  });
  const overriddenValues = deepMerge<Partial<Field>>(
    storedColumn?.overridden_properties
      ? _.pick(storedProperties, storedColumn.overridden_properties)
      : storedProperties,
    changes,
  );
  if (!overriddenProperties) {
    return overriddenValues;
  }

  const clearedProperties = _.difference(
    getWritableColumnPropertyNames(isNative).filter(
      (property) => property in changes,
    ),
    overriddenProperties,
  );
  return {
    ..._.omit(overriddenValues, clearedProperties),
    ...(!hasOriginalValues &&
      Object.fromEntries(
        clearedProperties.map((property) => [
          property,
          property === "display_name" ? storedColumn?.name : null,
        ]),
      )),
    overridden_properties: overriddenProperties,
  };
}

/**
 * Returns the columns to save for a model. Results of a query that reads the
 * model don't say what the model overrides, so that comes from `storedColumns`.
 */
export function getModelColumnsToSave({
  columns,
  storedColumns,
  isNative,
}: {
  columns: DatasetColumn[];
  storedColumns: DatasetColumn[];
  isNative: boolean;
}): DatasetColumn[] {
  const storedColumnsByName = new Map(
    storedColumns.map((column) => [column.name, column]),
  );
  return columns.map((column) => ({
    ...column,
    overridden_properties:
      column.overridden_properties ??
      getOverriddenProperties({
        storedColumn: storedColumnsByName.get(column.name),
        isNative,
      }),
  }));
}
