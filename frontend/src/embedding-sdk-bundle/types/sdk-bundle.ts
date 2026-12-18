import type { ComponentProps, JSXElementConstructor } from "react";

import type { MetabotSubscriber } from "embedding-sdk-bundle/components/private/MetabotSubscriber/MetabotSubscriber";
import type { SdkThemeProviderWithStore } from "embedding-sdk-bundle/components/private/SdkThemeProvider";
import type { CollectionBrowser } from "embedding-sdk-bundle/components/public/CollectionBrowser";
import type { ComponentProvider } from "embedding-sdk-bundle/components/public/ComponentProvider";
import type { CreateDashboardModal } from "embedding-sdk-bundle/components/public/CreateDashboardModal";
import type { CreateQuestion } from "embedding-sdk-bundle/components/public/CreateQuestion";
import type { DataApp } from "embedding-sdk-bundle/components/public/DataApp";
import type { DateRangeCalendar } from "embedding-sdk-bundle/components/public/DateRangeCalendar/DateRangeCalendar";
import type { DateRangePopover } from "embedding-sdk-bundle/components/public/DateRangePopover/DateRangePopover";
import type { InteractiveQuestion } from "embedding-sdk-bundle/components/public/InteractiveQuestion/InteractiveQuestion";
import type { MetabotQuestion } from "embedding-sdk-bundle/components/public/MetabotQuestion";
import type { SdkDebugInfo } from "embedding-sdk-bundle/components/public/SdkDebugInfo/SdkDebugInfo";
import type { StaticQuestion } from "embedding-sdk-bundle/components/public/StaticQuestion/StaticQuestion";
import type { EditableDashboard } from "embedding-sdk-bundle/components/public/dashboard/EditableDashboard";
import type { InteractiveDashboard } from "embedding-sdk-bundle/components/public/dashboard/InteractiveDashboard";
import type { StaticDashboard } from "embedding-sdk-bundle/components/public/dashboard/StaticDashboard";
import type { ResolveDatasetQuery } from "embedding-sdk-bundle/lib/create-metabase-query";
import type {
  ExecuteActionParams,
  ExecuteActionResult,
} from "embedding-sdk-bundle/lib/execute-action";
import type { ExportToPdfParams } from "embedding-sdk-bundle/lib/export-to-pdf";
import type {
  formatDate,
  formatDateRange,
} from "embedding-sdk-bundle/lib/format-date-range";
import type {
  QueryDatasetParams,
  QueryDatasetResult,
} from "embedding-sdk-bundle/lib/query-dataset";
import type {
  HttpActionPagesSnapshot,
  HttpActionPagesTarget,
  HttpActionReadSnapshot,
  HttpActionReadTarget,
  QueryHttpActionPagesParams,
  QueryHttpActionParams,
  QueryHttpActionResult,
} from "embedding-sdk-bundle/lib/query-http-action";
import type {
  QueryQuestionParams,
  QueryQuestionResult,
} from "embedding-sdk-bundle/lib/query-question";
import type { SdkStore, SdkStoreState } from "embedding-sdk-bundle/store/types";
import type {
  CreateDashboardValues,
  MetabaseDashboard,
} from "embedding-sdk-bundle/types";
import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";
import type {
  LoginStatus,
  MetabaseUser,
} from "embedding-sdk-bundle/types/user";
import type { FunctionSchemaValidationResult } from "embedding-sdk-shared/types/validation";
import type { PartialBy } from "metabase/common/types";

export type InternalComponent<TComponent extends JSXElementConstructor<any>> =
  JSXElementConstructor<ComponentProps<TComponent>> &
    PartialBy<TComponent & { schema?: FunctionSchema }, "schema">;
type InternalHook = () => void;
type ReduxStoreFactory = () => SdkStore;
type ReduxStoreSelector<T> = (state: SdkStoreState) => T;
type ReduxStoreUtilityFunction<
  TFunctionSignature extends (...params: any[]) => any,
> = (store: SdkStore) => TFunctionSignature;

/**
 * IMPORTANT!
 * Any rename/removal change for object is a breaking change between the SDK Bundle and the SDK NPM package,
 * and should be done via the deprecation of the field first.
 */
export type MetabaseEmbeddingSdkBundleExports = PublicExports &
  ReduxStoreExports &
  ReduxStoreUtilityFunctionExports &
  ReduxStoreSelectorsExports &
  InternalHooksExports &
  SchemaValidationUtils &
  InternalComponentExports &
  DateFormattingExports;

type PublicExports = {
  CollectionBrowser: InternalComponent<typeof CollectionBrowser>;
  CreateDashboardModal: InternalComponent<typeof CreateDashboardModal>;
  CreateQuestion: InternalComponent<typeof CreateQuestion>;
  DataApp?: InternalComponent<typeof DataApp>;
  DateRangeCalendar: typeof DateRangeCalendar;
  DateRangePopover: typeof DateRangePopover;
  EditableDashboard: InternalComponent<typeof EditableDashboard>;
  InteractiveDashboard: InternalComponent<typeof InteractiveDashboard>;
  InteractiveQuestion: InternalComponent<typeof InteractiveQuestion>;
  ComponentProvider: InternalComponent<typeof ComponentProvider>;
  MetabotQuestion: InternalComponent<typeof MetabotQuestion>;
  SdkDebugInfo: InternalComponent<typeof SdkDebugInfo>;
  StaticDashboard: InternalComponent<typeof StaticDashboard>;
  StaticQuestion: InternalComponent<typeof StaticQuestion>;
};

type ReduxStoreExports = {
  getSdkStore: ReduxStoreFactory;
};

type ReduxStoreUtilityFunctionExports = {
  resolveDatasetQuery: ReduxStoreUtilityFunction<
    ReturnType<ResolveDatasetQuery>
  >;
  createDashboard: ReduxStoreUtilityFunction<
    (params: CreateDashboardValues) => Promise<MetabaseDashboard>
  >;
  queryQuestion: ReduxStoreUtilityFunction<
    (params: QueryQuestionParams) => Promise<QueryQuestionResult>
  >;
  queryDataset: ReduxStoreUtilityFunction<
    (params: QueryDatasetParams) => Promise<QueryDatasetResult>
  >;
  executeAction: ReduxStoreUtilityFunction<
    (params: ExecuteActionParams) => Promise<ExecuteActionResult>
  >;
  exportToPdf: ReduxStoreUtilityFunction<
    (params: ExportToPdfParams) => Promise<void>
  >;
  queryHttpAction: ReduxStoreUtilityFunction<
    (params: QueryHttpActionParams) => QueryHttpActionResult
  >;
  queryHttpActionPages: ReduxStoreUtilityFunction<
    (params: QueryHttpActionPagesParams) => QueryHttpActionResult
  >;
};

type ReduxStoreSelectorsExports = {
  getApplicationName: ReduxStoreSelector<string>;
  getAvailableFonts: ReduxStoreSelector<string[]>;
  getLoginStatus: ReduxStoreSelector<LoginStatus>;
  getUser: ReduxStoreSelector<MetabaseUser | null>;
  getHttpActionReadSelector: (
    target: HttpActionReadTarget,
  ) => ReduxStoreSelector<HttpActionReadSnapshot>;
  getHttpActionPagesSelector: (
    target: HttpActionPagesTarget,
  ) => ReduxStoreSelector<HttpActionPagesSnapshot>;
};

type InternalHooksExports = {
  useInitData: InternalHook;
  useLogVersionInfo: InternalHook;
};

type SchemaValidationUtils = {
  validateFunctionSchema: (
    schema: any,
  ) => FunctionSchemaValidationResult<unknown[], unknown>;
};

type DateFormattingExports = {
  formatDate: typeof formatDate;
  formatDateRange: typeof formatDateRange;
};

type InternalComponentExports = {
  MetabotSubscriber: typeof MetabotSubscriber;
  SdkThemeProviderWithStore: typeof SdkThemeProviderWithStore;
};
