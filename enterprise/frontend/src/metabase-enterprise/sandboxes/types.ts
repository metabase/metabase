import type { UpdateDataPermissionParams } from "metabase/permissions";
import type { EnterpriseSharedState } from "metabase-enterprise/shared/reducer";
import type { EnterpriseState } from "metabase-enterprise/shared/types";
import type {
  DatasetQuery,
  GroupId,
  GroupTableAccessPolicyWrite,
  ParameterTarget,
  SandboxQuestion,
  TableId,
  UserAttributeKey,
} from "metabase-types/api";

export type RawGroupTableAccessPolicyParams = Pick<
  UpdateDataPermissionParams,
  "entityId" | "groupId" | "view"
>;

// route-param strings and UPDATE_DATA_PERMISSION payload numbers template
// into the same policy key
export type GroupTableAccessPolicyParams = {
  groupId: GroupId | string;
  tableId: TableId | string;
};

export interface SandboxesState extends EnterpriseState {
  plugins: {
    sandboxingPlugin: {
      groupTableAccessPolicies: Record<string, SandboxDraft>;
    };
    shared: EnterpriseSharedState;
  };
}

export type SandboxQueryDraft = {
  query: DatasetQuery;
  /** The sandbox questions that `query` may read. */
  questions: SandboxQuestion[];
};

export type SandboxDraft = {
  write: GroupTableAccessPolicyWrite;
  /**
   * The sandbox questions the sandbox's query reads at any depth once the page is saved, without the top sandbox
   * question: the stored ones it keeps, and the copies taken for this draft, which no sandbox uses until then.
   */
  questions: SandboxQuestion[];
};

export type AttributeRemappingsDraft = {
  [key: UserAttributeKey]: string | ParameterTarget | null;
};

export type MappingEditorEntry<T = string> = {
  key: UserAttributeKey;
  value: T;
};

export type DataAttributeMap<T = string> = Record<UserAttributeKey, T>;

export type MappingType<T = string> = Record<UserAttributeKey, T>;
