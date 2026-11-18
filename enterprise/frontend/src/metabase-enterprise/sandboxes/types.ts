import type { UpdateDataPermissionParams } from "metabase/permissions";
import type { EnterpriseSharedState } from "metabase-enterprise/shared/reducer";
import type { EnterpriseState } from "metabase-enterprise/shared/types";
import type {
  CardId,
  GroupId,
  GroupTableAccessPolicyWrite,
  ParameterTarget,
  TableId,
  UnsavedCard,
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
      groupTableAccessPolicies: Record<string, GroupTableAccessPolicyWrite>;
    };
    shared: EnterpriseSharedState;
  };
}

export type PolicyQuestionSource =
  | { questionId: CardId; questionObject?: never }
  | { questionObject: UnsavedCard; questionId?: never };

export type AttributeRemappingsDraft = {
  [key: UserAttributeKey]: string | ParameterTarget | null;
};

export type MappingEditorEntry<T = string> = {
  key: UserAttributeKey;
  value: T;
};

export type DataAttributeMap<T = string> = Record<UserAttributeKey, T>;

export type MappingType<T = string> = Record<UserAttributeKey, T>;
