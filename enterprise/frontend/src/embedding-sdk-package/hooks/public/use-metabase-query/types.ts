import type { MetabaseQueryObject } from "metabase/embedding-sdk/types/question";
import type {
  BooleanFilterOperator,
  DefaultFilterOperator,
  ExcludeDateFilterOperator,
  FilterOperator as LibFilterOperator,
  StringFilterOperator as LibStringFilterOperator,
  NumberFilterOperator,
  SpecificDateFilterOperator,
  TimeFilterOperator,
} from "metabase-lib/common";
import type { TemporalUnit } from "metabase-types/api";

import type {
  FieldSchema,
  MetricSchema,
  QueryData,
  SchemaColumn,
  SchemaJavaScriptType,
  SchemaValue,
  TableSchema,
} from "../data-schema";

type Values<T> = T[keyof T];
type UnionToIntersection<TUnion> = (
  TUnion extends unknown ? (value: TUnion) => void : never
) extends (value: infer TIntersection) => void
  ? TIntersection
  : never;

/**
 * A column a data app query returns, as `defineQuery` declares it.
 *
 * @category useMetabaseQuery
 */
export type MetabaseQueryColumn = SchemaColumn & { type: "column" };

/**
 * What `defineQuery` wraps: the question `entityId` names, and the columns it
 * returns by name. With `enabled: false`, the hooks do not run the query.
 *
 * @category useMetabaseQuery
 */
export type MetabaseQueryDefinition = {
  entityId: string;
  columns: Record<string, MetabaseQueryColumn>;
  enabled?: boolean;
};

/**
 * What the query hooks and mocks take: a `defineQuery` definition, or the
 * query of an app built for Metabase 65 or 66.
 */
export type AnyQueryDefinition = MetabaseQueryDefinition | MetabaseQueryOptions;

// `name` names the result column, which is how a later stage refers to it. A
// query with two aggregations of the same kind needs it to tell them apart.
export type CountAggregation<TName extends string = string> = {
  type: "operator";
  operator: "count";
  args: [];
  name?: TName;
};

export type FieldAggregationOperator =
  | "sum"
  | "avg"
  | "median"
  | "distinct"
  | "min"
  | "max";

export type FieldAggregation<
  TOperator extends FieldAggregationOperator = FieldAggregationOperator,
  TDimension = unknown,
  TName extends string = string,
> = {
  type: "operator";
  operator: TOperator;
  args: readonly [TDimension];
  name?: TName;
};

// Every percentile result column has the same default name, so `name` is required
export type PercentileAggregation<
  TDimension = unknown,
  TName extends string = string,
> = {
  type: "operator";
  operator: "percentile";
  args: readonly [TDimension, PercentileValue];
  name: TName;
};

/** A value between 0 and 1: 0.95 is the 95th percentile */
export type PercentileValue = { type: "literal"; value: number };

export type AggregationResultColumnDefaultName<TOperator> =
  TOperator extends "distinct" ? "count" : TOperator;

export type AggregationResultColumnJavaScriptType<TOperator, TDimension> =
  TOperator extends "min" | "max"
    ? TDimension extends {
        jsType?: infer TJavaScriptType extends SchemaJavaScriptType;
      }
      ? [Exclude<NonNullable<TJavaScriptType>, "unknown">] extends [never]
        ? "number"
        : Exclude<NonNullable<TJavaScriptType>, "unknown">
      : "number"
    : "number";

export type AggregationColumn<
  TName extends string = string,
  TJavaScriptType extends SchemaJavaScriptType = SchemaJavaScriptType,
> = {
  name: TName;
  displayName: string;
  jsType: TJavaScriptType;
};

export type CountAggregationSchema<TName extends string = "count"> =
  CountAggregation<TName> & {
    columns: readonly [AggregationColumn<TName, "number">];
  };

export type FieldAggregationSchema<
  TOperator extends FieldAggregationOperator = FieldAggregationOperator,
  TDimension = unknown,
  TName extends string = AggregationResultColumnDefaultName<TOperator>,
> = FieldAggregation<TOperator, TDimension, TName> & {
  columns: readonly [
    AggregationColumn<
      TName,
      AggregationResultColumnJavaScriptType<TOperator, TDimension>
    >,
  ];
};

export type PercentileAggregationSchema<
  TDimension = unknown,
  TName extends string = string,
> = PercentileAggregation<TDimension, TName> & {
  columns: readonly [AggregationColumn<TName, "number">];
};

type AggregationForDimension<TDimension> =
  | CountAggregation
  | FieldAggregation<
      "sum" | "avg" | "median",
      NumericAggregationDimension<TDimension>
    >
  | FieldAggregation<"min" | "max", OrderableAggregationDimension<TDimension>>
  | FieldAggregation<"distinct", TDimension>
  | PercentileAggregation<NumericAggregationDimension<TDimension>>;

type FirstSchemaColumn<TAggregation> = TAggregation extends {
  columns?: readonly [infer TColumn, ...unknown[]];
}
  ? TColumn
  : SchemaColumn;

/**
 * A Measure or Metric that the query of an app built for Metabase 65 or 66
 * aggregates, as `aggregations.measure` and `aggregations.metric` name it. A
 * dynamic query cannot aggregate one.
 */
export type SavedAggregation<
  TType extends "measure" | "metric" = "measure" | "metric",
> = {
  type: TType;
  columns?: readonly SchemaColumn[];
};

export type NamedSavedAggregation<
  TAggregation = unknown,
  TName extends string = string,
> = {
  name: TName;
  value: TAggregation;
  columns: readonly [
    Omit<FirstSchemaColumn<TAggregation>, "name"> & { name: TName },
  ];
};

type AggregationDimensionWithJavaScriptType<
  TDimension,
  TJavaScriptType extends SchemaJavaScriptType,
> = TDimension extends unknown
  ? TDimension extends { jsType?: infer TDimensionJavaScriptType }
    ? Extract<
        NonNullable<TDimensionJavaScriptType>,
        TJavaScriptType
      > extends never
      ? never
      : TDimension
    : TDimension
  : never;

export type NumericAggregationDimension<TDimension> =
  AggregationDimensionWithJavaScriptType<TDimension, "number">;

export type OrderableAggregationDimension<TDimension> =
  AggregationDimensionWithJavaScriptType<
    TDimension,
    "string" | "number" | "boolean" | "Date"
  >;

export type FilterOperator =
  | Exclude<LibFilterOperator, "inside">
  | "time-interval";

type UnaryFilterOperator = "is-empty" | "not-empty" | "is-null" | "not-null";
type BetweenFilterOperator = "between";
type TimeIntervalFilterOperator = "time-interval";
type StringFilterOperator = LibStringFilterOperator | DefaultFilterOperator;
type DateFilterOperator =
  | SpecificDateFilterOperator
  | ExcludeDateFilterOperator
  | TimeFilterOperator
  | ">="
  | "<="
  | "time-interval";

type FilterOperatorForDimension<TDimension> = TDimension extends {
  jsType?: infer TJavaScriptType;
}
  ? NonNullable<TJavaScriptType> extends "string"
    ? StringFilterOperator
    : NonNullable<TJavaScriptType> extends "number"
      ? NumberFilterOperator
      : NonNullable<TJavaScriptType> extends "boolean"
        ? BooleanFilterOperator
        : NonNullable<TJavaScriptType> extends "Date"
          ? DateFilterOperator
          : FilterOperator
  : FilterOperator;

export type UnaryFilterOperatorForDimension<TDimension> = Extract<
  FilterOperatorForDimension<TDimension>,
  UnaryFilterOperator
>;

export type BetweenFilterOperatorForDimension<TDimension> = Extract<
  FilterOperatorForDimension<TDimension>,
  BetweenFilterOperator
>;

export type TimeIntervalFilterOperatorForDimension<TDimension> = Extract<
  FilterOperatorForDimension<TDimension>,
  TimeIntervalFilterOperator
>;

export type ValueFilterOperatorForDimension<TDimension> = Exclude<
  FilterOperatorForDimension<TDimension>,
  UnaryFilterOperator | BetweenFilterOperator | TimeIntervalFilterOperator
>;

export type FilterForOperator<
  TDimension,
  TOperator extends FilterOperatorForDimension<TDimension>,
> = {
  type: "operator";
  operator: TOperator;
  args: readonly [
    TDimension,
    ...{
      type: "literal";
      value: FilterLiteralValue;
    }[],
  ];
};

type FilterForDimension<TDimension> = TDimension extends unknown
  ? {
      type: "operator";
      operator: FilterOperatorForDimension<TDimension>;
      args: readonly [
        TDimension,
        ...{
          type: "literal";
          value: FilterLiteralValue;
        }[],
      ];
    }
  : never;

export type FilterLiteralValue = string | number | bigint | boolean;

type DateBucketDimension<TDimension> = TDimension extends unknown
  ? TDimension extends { jsType?: infer TJavaScriptType }
    ? "Date" extends NonNullable<TJavaScriptType>
      ? TDimension
      : never
    : TDimension
  : never;

type NonDateBucketDimension<TDimension> = TDimension extends unknown
  ? TDimension extends { jsType?: infer TJavaScriptType }
    ? "Date" extends NonNullable<TJavaScriptType>
      ? never
      : TDimension
    : never
  : never;

export type BreakoutOptionsArgument<TDimension> = [
  DateBucketDimension<TDimension>,
] extends [never]
  ? { unit?: never; binning?: BinningOptions }
  : { unit?: TemporalUnit; binning?: BinningOptions };

export type BreakoutObjectForDimension<TDimension> =
  | ([DateBucketDimension<TDimension>] extends [never]
      ? never
      : DateBucketDimension<TDimension> & {
          unit?: TemporalUnit;
          binning?: BinningOptions;
        })
  | ([NonDateBucketDimension<TDimension>] extends [never]
      ? never
      : NonDateBucketDimension<TDimension> & {
          unit?: never;
          binning?: BinningOptions;
        });

export type NamedBreakout<TColumn = unknown, TName extends string = string> = {
  type: "breakout";
  name: TName;
  column: TColumn;
};

type BreakoutForDimension<TDimension> =
  | (TDimension & { unit?: never; binning?: never })
  | BreakoutObjectForDimension<TDimension>
  | NamedBreakout<TDimension | BreakoutObjectForDimension<TDimension>>;

export type MetabaseOrderByDirection = "asc" | "desc";

type OrderByObjectForDimension<TDimension> =
  BreakoutObjectForDimension<TDimension> & {
    direction?: MetabaseOrderByDirection;
  };

type OrderByForDimension<TDimension> =
  | (TDimension & { direction?: MetabaseOrderByDirection })
  | OrderByObjectForDimension<TDimension>
  | AggregationResultOrderBy;

type AggregationResultOrderBy = {
  type: "column";
  name: string;
  direction?: MetabaseOrderByDirection;
};

/**
 * Allowed bin counts, for use with the num-bins binning strategy.
 **/
export type BinCount = 10 | 50 | 100;

export type DefaultBinningOptions = {
  strategy: "default";
};

export type NumBinsBinningOptions = {
  strategy: "num-bins";
  numBins: BinCount;
};

export type BinWidthBinningOptions = {
  strategy: "bin-width";
  binWidth: number;
};

export type BinningOptions =
  | DefaultBinningOptions
  | NumBinsBinningOptions
  | BinWidthBinningOptions;

/**
 * The clauses of a stage over the columns `TDimension`. The query of an app
 * built for Metabase 65 or 66 also filters by a Segment of its table.
 */
type StageClauses<TDimension, TAggregation, TFilter = never> = {
  filters?: readonly (TFilter | FilterForDimension<TDimension>)[];
  orderBys?: readonly OrderByForDimension<TDimension>[];
  limit?: number;
  enabled?: boolean;
} & (
  | {
      breakouts?: undefined;
      aggregations?: readonly TAggregation[];
    }
  | {
      breakouts: readonly BreakoutForDimension<TDimension>[];
      aggregations: readonly [TAggregation, ...TAggregation[]];
    }
);

export type RequireAggregationsForBreakouts<TQuery> = TQuery extends {
  breakouts: readonly [unknown, ...unknown[]];
}
  ? TQuery extends { aggregations: readonly [unknown, ...unknown[]] }
    ? unknown
    : { aggregations: readonly [unknown, ...unknown[]] }
  : unknown;

type AggregationClauseDimension<TAggregation> = TAggregation extends {
  args: readonly [infer TDimension, ...unknown[]];
}
  ? TDimension
  : unknown;

type AggregationClauseColumnName<TAggregation, TOperator> =
  TAggregation extends { name: infer TName extends string }
    ? TName
    : Extract<AggregationResultColumnDefaultName<TOperator>, string>;

type AggregationResultColumn<TAggregation> = TAggregation extends {
  columns: infer TColumns;
}
  ? TupleElement<NonNullable<TColumns>>
  : TAggregation extends { type: "operator"; operator: infer TOperator }
    ? AggregationColumn<
        AggregationClauseColumnName<TAggregation, TOperator>,
        AggregationResultColumnJavaScriptType<
          TOperator,
          AggregationClauseDimension<TAggregation>
        >
      >
    : never;

export type AggregationResultColumnName<TAggregation> = [
  AggregationResultColumn<TAggregation>,
] extends [never]
  ? string
  : ColumnName<AggregationResultColumn<TAggregation>>;

type ColumnName<TColumn> = TColumn extends { name: infer TName }
  ? TName
  : never;

type QueryGroupedColumnNames<TQuery> =
  | ColumnName<QueryBreakoutColumns<TQuery>>
  | (TQuery extends { aggregations?: infer TAggregations }
      ? AggregationResultColumnName<TupleElement<NonNullable<TAggregations>>>
      : never);

type AggregatesResultColumns<TQuery> = TQuery extends {
  aggregations: readonly [unknown, ...unknown[]];
}
  ? true
  : false;

type OrderByWithName<TOrderBy, TNames> = TOrderBy extends
  | { tableId: unknown }
  | { sourceFieldId: unknown }
  ? TOrderBy
  : TOrderBy extends { type: "column"; name: infer TName }
    ? [TName] extends [TNames]
      ? TOrderBy
      : { orderByColumnNames: `${TNames & string}` }
    : TOrderBy;

/**
 * Narrows the name-only order-bys of `TQuery` to `TNames`. An order-by on a
 * table's field, in the query of an app built for Metabase 65 or 66, names no
 * result column.
 */
type RequireOrderByNames<TQuery, TNames> = [TNames] extends [never]
  ? unknown
  : TQuery extends { orderBys: infer TOrderBys extends readonly unknown[] }
    ? {
        orderBys: {
          [TIndex in keyof TOrderBys]: OrderByWithName<
            TOrderBys[TIndex],
            TNames
          >;
        };
      }
    : unknown;

/** Requires a grouped stage's name-only order-bys to name one of its breakout or aggregation columns. */
export type RequireGroupedOrderByNames<TQuery> =
  AggregatesResultColumns<TQuery> extends true
    ? RequireOrderByNames<TQuery, QueryGroupedColumnNames<TQuery>>
    : unknown;

/** Requires a dynamic stage's name-only order-bys to name its own grouped columns, or else the query's columns. */
type RequireDynamicOrderByNames<TQuery, TDynamic> =
  AggregatesResultColumns<TDynamic> extends true
    ? RequireGroupedOrderByNames<TDynamic>
    : RequireOrderByNames<TDynamic, ColumnName<QueryColumns<TQuery>>>;

type EmptyRow = Record<never, never>;

type ColumnRow<TColumn> = TColumn extends SchemaColumn
  ? string extends TColumn["name"]
    ? EmptyRow
    : { [TName in TColumn["name"]]: SchemaValue<TColumn> }
  : EmptyRow;

type RowsFromColumns<TColumn> = [TColumn] extends [never]
  ? EmptyRow
  : UnionToIntersection<TColumn extends unknown ? ColumnRow<TColumn> : never>;

type TupleElement<TValue> = TValue extends readonly unknown[]
  ? TValue[number]
  : never;

type QueryAggregationColumns<TQuery> = TQuery extends {
  aggregations?: infer TAggregations;
}
  ? AggregationResultColumn<TupleElement<NonNullable<TAggregations>>>
  : never;

/**
 * Whether a stage returns only the columns it asks for, its fields, breakouts
 * and aggregations, and none of the columns it reads.
 */
type ReshapesResultColumns<TQuery> = TQuery extends { fields: unknown }
  ? true
  : TQuery extends { aggregations: unknown }
    ? true
    : TQuery extends { breakouts: unknown }
      ? true
      : false;

/**
 * The columns a query returns: the `columns` of its definition, or the columns
 * that the query of an app built for Metabase 65 or 66 selects from its source.
 */
type QueryColumns<TQuery> = TQuery extends { columns: infer TColumns }
  ? Values<TColumns>
  : TQuery extends { source: infer TSource }
    ?
        | SourceColumns<TSource, TQuery>
        | QueryFieldColumns<TQuery>
        | QueryBreakoutColumns<TQuery>
        | QueryAggregationColumns<TQuery>
    : never;

/**
 * A column the query returns, which is what the dynamic clauses take: the
 * column itself, as in `query.columns.TOTAL`, or a reference to it by name.
 */
export type MetabaseDynamicColumn<TQuery = unknown> = [
  QueryColumns<TQuery>,
] extends [never]
  ? MetabaseQueryColumn
  : QueryColumns<TQuery> | ColumnNameReference<QueryColumns<TQuery>>;

/** A result column referenced by its name alone, typed by the column's `jsType`. */
type ColumnNameReference<TColumn> = TColumn extends SchemaColumn
  ? { type: "column"; name: TColumn["name"] } & (TColumn extends {
      jsType: infer TJavaScriptType;
    }
      ? { jsType?: TJavaScriptType }
      : unknown)
  : never;

type ColumnByName<TColumns, TColumn> = TColumn extends { name: infer TName }
  ? [Extract<TColumns, { name: TName }>] extends [never]
    ? TColumn
    : Extract<TColumns, { name: TName }>
  : TColumn;

type BreakoutColumn<TColumns, TBreakout> =
  TBreakout extends NamedBreakout<infer TColumn, infer TName>
    ? Omit<ColumnByName<TColumns, TColumn>, "name"> & { name: TName }
    : ColumnByName<TColumns, TBreakout>;

/**
 * The columns of a stage's breakouts. A breakout that names a column of
 * `TColumns`, the columns the stage reads, takes that column's type.
 */
type QueryBreakoutColumns<TQuery, TColumns = never> = TQuery extends {
  breakouts?: infer TBreakouts;
}
  ? BreakoutColumn<TColumns, TupleElement<NonNullable<TBreakouts>>>
  : never;

/**
 * Clauses that the hooks run as a second stage, on the columns that the query
 * returns. They are the part of a query that a UI changes at runtime.
 */
export type MetabaseDynamicQuery<TQuery = unknown> = StageClauses<
  MetabaseDynamicColumn<TQuery>,
  AggregationForDimension<MetabaseDynamicColumn<TQuery>>
>;

type InferResultSchema<TQuery, TDynamic> =
  ReshapesResultColumns<TDynamic> extends true
    ? RowsFromColumns<
        | QueryBreakoutColumns<TDynamic, QueryColumns<TQuery>>
        | QueryAggregationColumns<TDynamic>
      >
    : RowsFromColumns<QueryColumns<TQuery>>;

export type UseMetabaseQueryResult<TQuery = unknown, TDynamic = undefined> = {
  data: QueryData<InferResultSchema<TQuery, TDynamic>> | null;
  isLoading: boolean;
  error: unknown;
  refetch: () => Promise<void>;
};

export type MetabaseQueryRow<TQuery, TDynamic = undefined> = NonNullable<
  UseMetabaseQueryResult<TQuery, TDynamic>["data"]
>["rows"][number];

/**
 * Marks a query as declared through `defineQuery`. The query hooks accept only
 * marked queries, so an inline query object is a compile-time error.
 *
 * @category useMetabaseQuery
 */
export declare class DefinedQuery {
  private readonly definedWithDefineQuery: true;
}

export type DynamicQueryArgument<TQuery, TDynamic> = TDynamic &
  (TDynamic extends MetabaseDynamicQuery<TQuery>
    ? RequireAggregationsForBreakouts<TDynamic> &
        RequireDynamicOrderByNames<TQuery, TDynamic>
    : MetabaseDynamicQuery<TQuery>);

export type UseMetabaseQuery = <
  const TQuery extends AnyQueryDefinition & DefinedQuery,
  const TDynamic = undefined,
>(
  query: TQuery,
  dynamicQuery?: DynamicQueryArgument<TQuery, TDynamic>,
) => UseMetabaseQueryResult<TQuery, TDynamic>;

export type UseMetabaseQueryObject = <
  const TQuery extends AnyQueryDefinition & DefinedQuery,
  const TDynamic = undefined,
>(
  query: TQuery,
  dynamicQuery?: DynamicQueryArgument<TQuery, TDynamic>,
) => UseMetabaseQueryObjectResult;

export type UseMetabaseQueryObjectResult = {
  query: MetabaseQueryObject | null;
  error: unknown;
  isLoading: boolean;
};

// ============================================================================
// Queries of apps built for Metabase 65 and 66, by a `source` from the app's
// `metabase.schema.ts` and clauses. They stay deprecated until no supported
// Metabase runs them.
// ============================================================================

type FieldValues<TEntity> = TEntity extends {
  fields?: infer TFields;
}
  ? Values<NonNullable<TFields>>
  : never;

type FieldNames<TEntity> =
  FieldValues<TEntity> extends { name: infer TName } ? TName : string;

type SegmentIds<TEntity> = TEntity extends { segments?: infer TSegments }
  ? Values<NonNullable<TSegments>> extends { id: infer TId }
    ? TId
    : never
  : never;

type MeasureIds<TEntity> = TEntity extends { measures?: infer TMeasures }
  ? Values<NonNullable<TMeasures>> extends { id: infer TId }
    ? TId
    : never
  : never;

type SourceQuerySpec<TTable> = {
  type: "table";
  id: TTable extends { id: infer TId extends number } ? TId : number;
};

type TableId<TTable> = TTable extends { id: infer TId extends number }
  ? TId
  : number;

type SegmentReference<TTable = unknown> = {
  type: "segment";
  id: [SegmentIds<TTable>] extends [never] ? number : SegmentIds<TTable>;
  tableId?: TableId<TTable>;
};

type MeasureReference<TTable = unknown> = {
  type: "measure";
  id: [MeasureIds<TTable>] extends [never] ? number : MeasureIds<TTable>;
  tableId?: TableId<TTable>;
  columns?: readonly SchemaColumn[];
};

/**
 * Metrics with table source emits `sourceTableId`. Its `mappedTableIds` can include
 * joined tables exposed by generated dimensions, so once `sourceTableId` matches the
 * source table, `mappedTableIds` must stay wider than the source table id.
 *
 * The second branch is a fallback for Metric metadata without `sourceTableId`.
 * In that shape, `mappedTableIds` is the only available compile-time proof,
 * so each mapped id must match the query source table.
 */
type MetricReference<TTable = unknown> = Omit<
  MetricSchema,
  "mappedTableIds" | "sourceCardId" | "sourceTableId"
> & {
  type: "metric";

  // Metrics based on saved questions are not yet supported
  // TODO(EMB-2045): add support for saved questions as metric sources
  sourceCardId?: never;
} & (
    | {
        sourceTableId: TableId<TTable>;
        mappedTableIds?: readonly number[];
      }
    | {
        sourceTableId?: TableId<TTable>;
        mappedTableIds: readonly TableId<TTable>[];
      }
  );

/**
 * A field of the table that the query of an app built for Metabase 65 or 66
 * reads, as its `metabase.schema.ts` lists it.
 *
 * @deprecated Refer to a column of the question that a `defineQuery`
 * definition names, as in `query.columns.TOTAL`, or by its name alone.
 */
export type MetabaseLocalFieldReference<TTable = unknown> = Omit<
  FieldSchema,
  "sourceFieldId" | "tableId"
> & {
  type: "column";
  name: [FieldNames<TTable>] extends [never] ? string : FieldNames<TTable>;
  tableId: TableId<TTable>;

  // Fields with `sourceFieldId` are FK-joined dimensions; keep them out of the
  // "local source table" branch so table ownership checks stay strict.
  sourceFieldId?: never;
};

type JoinedFieldReference = Omit<FieldSchema, "sourceFieldId" | "tableId"> & {
  type: "column";
  sourceFieldId: number;

  // Joined fields are scoped through the source FK field, not by declaring
  // themselves as fields on the query's source table.
  tableId?: never;
};

type FieldReference<TTable = unknown> =
  | MetabaseLocalFieldReference<TTable>
  | JoinedFieldReference;

type AnyAggregation<TTable = unknown> =
  | AggregationForDimension<FieldReference<TTable>>
  | MeasureReference<TTable>
  | MetricReference<TTable>
  | NamedSavedAggregation<MeasureReference<TTable> | MetricReference<TTable>>;

/**
 * A breakout of the query of an app built for Metabase 65 or 66.
 *
 * @deprecated Pass breakouts in the dynamic query, on the columns of the
 * question that a `defineQuery` definition names.
 */
export type MetabaseBreakout<TTable = unknown> = BreakoutForDimension<
  FieldReference<TTable>
>;

/**
 * An order-by of the query of an app built for Metabase 65 or 66.
 *
 * @deprecated Pass order-bys in the dynamic query, on the columns of the
 * question that a `defineQuery` definition names.
 */
export type MetabaseOrderBy<TTable = unknown> = OrderByForDimension<
  FieldReference<TTable>
>;

type TableQuery<TTable> = {
  source: TTable extends TableSchema ? SourceQuerySpec<TTable> : TableSchema;
  fields?: readonly FieldReference<TTable>[];
  /**
   * The entity ID of the query's question. A production build runs that
   * question, and the dev preview runs the query on its `source`.
   */
  entityId?: string;
} & StageClauses<
  FieldReference<TTable>,
  AnyAggregation<TTable>,
  SegmentReference<TTable>
>;

/**
 * The saved question that the query of an app built against an older package
 * runs, by its entity ID.
 *
 * @deprecated Name the question by `entityId` in a `defineQuery` definition.
 */
export type LegacyQuestionSource = { type: "card"; entityId: string };

type LegacyQuestionQuery = {
  source: LegacyQuestionSource;
  enabled?: boolean;
  fields?: never;
  filters?: never;
  aggregations?: never;
  breakouts?: never;
  orderBys?: never;
  limit?: never;
};

/**
 * The query of an app built for Metabase 65 or 66: a table of its
 * `metabase.schema.ts` and clauses, or a saved question.
 *
 * @deprecated Use a `MetabaseQueryDefinition`, which names the question by
 * `entityId` and lists its `columns`. `mb data-app generate-queries` generates
 * the definitions from the app's question files.
 */
export type MetabaseQueryOptions<TEntity = unknown, _TSchema = unknown> =
  | TableQuery<TEntity>
  | LegacyQuestionQuery;

type QueryFieldColumns<TQuery> = TQuery extends { fields?: infer TFields }
  ? TupleElement<NonNullable<TFields>>
  : never;

/**
 * The columns of a source that a query returns when it selects no fields and
 * groups by nothing: a table's fields, or a question's columns.
 */
type SourceColumns<TSource, TQuery> =
  ReshapesResultColumns<TQuery> extends true
    ? never
    :
        | FieldValues<TSource>
        | (TSource extends { columns?: infer TColumns }
            ? TupleElement<NonNullable<TColumns>>
            : never);
