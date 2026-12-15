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
  QueryData,
  SchemaColumn,
  SchemaJavaScriptType,
  SchemaValue,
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
export type MetabaseQueryColumn = {
  type: "column";
  name: string;
  displayName?: string;
  jsType?: SchemaJavaScriptType;
};

/**
 * What `defineQuery` wraps: the question `entityId` names, and the columns it
 * returns by name. `enabled: false` holds the query back.
 *
 * @category useMetabaseQuery
 */
export type MetabaseQueryDefinition = {
  entityId: string;
  columns: Record<string, MetabaseQueryColumn>;
  enabled?: boolean;
};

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
 * A Measure or Metric of an app built against an older SDK. A data app query
 * cannot aggregate one; `aggregations.measure` and `aggregations.metric` serve
 * only those apps.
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

/** The clauses of a stage over the columns `TDimension` that the query returns. */
type StageClauses<TDimension, TAggregation> = {
  filters?: readonly FilterForDimension<TDimension>[];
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

type RequireAggregationsForBreakouts<TQuery> = TQuery extends {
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

type OrderByWithName<TOrderBy, TNames> = TOrderBy extends {
  type: "column";
  name: infer TName;
}
  ? [TName] extends [TNames]
    ? TOrderBy
    : { orderByColumnNames: `${TNames & string}` }
  : TOrderBy;

/** Narrows the order-bys of `TQuery` to `TNames`. */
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

/** Requires a grouped stage's order-bys to name one of its breakout or aggregation columns. */
type RequireGroupedOrderByNames<TQuery> =
  AggregatesResultColumns<TQuery> extends true
    ? RequireOrderByNames<TQuery, QueryGroupedColumnNames<TQuery>>
    : unknown;

/** Requires a dynamic stage's order-bys to name its own grouped columns, or else the query's columns. */
type RequireDynamicOrderByNames<TQuery, TDynamic> =
  AggregatesResultColumns<TDynamic> extends true
    ? RequireGroupedOrderByNames<TDynamic>
    : RequireOrderByNames<TDynamic, ColumnName<DefinitionColumns<TQuery>>>;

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

type BreakoutColumn<TBreakout> =
  TBreakout extends NamedBreakout<infer TColumn, infer TName>
    ? Omit<TColumn, "name"> & { name: TName }
    : TBreakout;

type QueryBreakoutColumns<TQuery> = TQuery extends {
  breakouts?: infer TBreakouts;
}
  ? BreakoutColumn<TupleElement<NonNullable<TBreakouts>>>
  : never;

type QueryAggregationColumns<TQuery> = TQuery extends {
  aggregations?: infer TAggregations;
}
  ? AggregationResultColumn<TupleElement<NonNullable<TAggregations>>>
  : never;

/** Whether the dynamic clauses group the query, so that the result has only their columns. */
type ReshapesResultColumns<TDynamic> = TDynamic extends {
  aggregations: unknown;
}
  ? true
  : TDynamic extends { breakouts: unknown }
    ? true
    : false;

type DefinitionColumns<TQuery> = TQuery extends { columns: infer TColumns }
  ? Values<TColumns>
  : never;

/**
 * A column the query returns, which is what the dynamic clauses take: the
 * column itself, as in `query.columns.TOTAL`, or a reference to it by name.
 */
export type MetabaseDynamicColumn<TQuery = unknown> = [
  DefinitionColumns<TQuery>,
] extends [never]
  ? MetabaseQueryColumn
  : DefinitionColumns<TQuery> | ColumnNameReference<DefinitionColumns<TQuery>>;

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

type DynamicBreakoutColumn<TColumns, TBreakout> =
  TBreakout extends NamedBreakout<infer TColumn, infer TName>
    ? Omit<ColumnByName<TColumns, TColumn>, "name"> & { name: TName }
    : ColumnByName<TColumns, TBreakout>;

type DynamicBreakoutColumns<TColumns, TDynamic> = TDynamic extends {
  breakouts?: infer TBreakouts;
}
  ? DynamicBreakoutColumn<TColumns, TupleElement<NonNullable<TBreakouts>>>
  : never;

/**
 * Clauses layered on top of a query, which are the part a UI changes at
 * runtime. They run as their own stage, on the columns the query returns.
 */
export type MetabaseDynamicQuery<TQuery = unknown> = StageClauses<
  MetabaseDynamicColumn<TQuery>,
  AggregationForDimension<MetabaseDynamicColumn<TQuery>>
>;

type InferResultSchema<TQuery, TDynamic> =
  ReshapesResultColumns<TDynamic> extends true
    ? RowsFromColumns<
        | DynamicBreakoutColumns<DefinitionColumns<TQuery>, TDynamic>
        | QueryAggregationColumns<TDynamic>
      >
    : RowsFromColumns<DefinitionColumns<TQuery>>;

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
  const TQuery extends MetabaseQueryDefinition & DefinedQuery,
  const TDynamic = undefined,
>(
  query: TQuery,
  dynamicQuery?: DynamicQueryArgument<TQuery, TDynamic>,
) => UseMetabaseQueryResult<TQuery, TDynamic>;

export type UseMetabaseQueryObject = <
  const TQuery extends MetabaseQueryDefinition & DefinedQuery,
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
