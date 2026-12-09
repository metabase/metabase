// eslint-disable-next-line metabase/no-external-references-for-sdk-package-code
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
// eslint-disable-next-line metabase/no-external-references-for-sdk-package-code
import { defineBuildInfo } from "metabase/embedding-sdk/lib/define-build-info";
// eslint-disable-next-line metabase/no-external-references-for-sdk-package-code
import { defineGlobalDependencies } from "metabase/embedding-sdk/lib/define-global-dependencies";

EMBEDDING_SDK_CONFIG.isEmbeddingSdk = true;

defineBuildInfo("METABASE_EMBEDDING_SDK_PACKAGE_BUILD_INFO");
defineGlobalDependencies();

export {
  DataAppRouter,
  type DataAppRouterProps,
} from "./data-apps/public/components/DataAppRouter";
export {
  DataAppLink,
  type DataAppLinkProps,
} from "./data-apps/public/components/DataAppLink";
export { DateRangeCalendar } from "./components/public/DateRangeCalendar";
export { DateRangePopover } from "./components/public/DateRangePopover";
export type {
  DateRangeCalendarProps,
  DateRangeValue,
} from "embedding-sdk-bundle/components/public/DateRangeCalendar/DateRangeCalendar";
export type {
  DateRangePopoverPosition,
  DateRangePopoverProps,
} from "embedding-sdk-bundle/components/public/DateRangePopover/DateRangePopover";
export {
  useDateFormatter,
  type DateFormatter,
} from "./hooks/public/use-date-formatter";
export type {
  FormatDateOptions,
  FormatDateRangeOptions,
} from "embedding-sdk-bundle/lib/format-date-range";
export { copy } from "./lib/public/copy";
export {
  exportToPdf,
  type ExportToPdfOptions,
} from "./lib/public/export-to-pdf";
export {
  useDataAppLocation,
  type UseDataAppLocationResult,
} from "./data-apps/public/hooks/use-data-app-location";
export { defineQuery } from "./hooks/public/use-metabase-query/define-query";
export { defineAction } from "./hooks/public/use-action/define-action";
export { defineHttpAction } from "./hooks/public/use-action/define-http-action";
export { useDataAppAction as useAction } from "./hooks/public/use-action";
export {
  useActionQuery,
  type RefetchActionQueryOptions,
  type UseActionQueryOptions,
  type UseActionQueryResult,
} from "./hooks/public/use-action-query";
export {
  useActionInfiniteQuery,
  type UseActionInfiniteQueryOptions,
  type UseActionInfiniteQueryResult,
} from "./hooks/public/use-action-infinite-query";
export {
  aggregations,
  breakout,
  filter,
  orderBy,
  useMetabaseQuery,
  useMetabaseQueryObject,
} from "./hooks/public/use-metabase-query";
export type {
  DefinedQuery,
  LegacyQuestionSource,
  MetabaseLocalFieldReference,
  MetabaseBreakout,
  MetabaseDynamicColumn,
  MetabaseDynamicQuery,
  MetabaseOrderBy,
  MetabaseQueryColumn,
  MetabaseQueryDefinition,
  MetabaseQueryOptions,
  MetabaseQueryObject,
  MetabaseOrderByDirection,
  UseMetabaseQueryObjectResult,
  MetabaseQueryRow,
  UseMetabaseQueryResult,
} from "./hooks/public/use-metabase-query";
export type {
  ActionDefinition,
  ActionExecuteError,
  ActionKindFromDefinition,
  ActionParameterDefinition,
  ActionParametersFromDefinition,
  DefinedAction,
  DefinedHttpAction,
  ExecuteHttpActionOptions,
  HttpActionParameters,
  HttpActionResult,
  HttpActionTypes,
  HttpParameterType,
  HttpResultType,
  ImplicitActionDefinition,
  TableActionDefinition,
  UseHttpActionResult,
} from "./hooks/public/use-action";
export type {
  DataAppFactory,
  DataAppMetabaseProviderProps,
} from "metabase-enterprise/data-apps/sandbox/types";
