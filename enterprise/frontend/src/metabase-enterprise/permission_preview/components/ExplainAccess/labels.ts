import { t } from "ttag";

import type { ColorName } from "metabase/ui/colors/types";
import type { IconName } from "metabase-types/api";

import type { TableStatus } from "./explain";

export type ValueStatus = {
  label: string;
  icon: IconName;
  color: ColorName;
};

export function getCollectionStatus(value: string): ValueStatus {
  switch (value) {
    case "curate":
      return { label: t`Curate`, icon: "check", color: "feedback-positive" };
    case "view":
      return { label: t`View`, icon: "eye", color: "feedback-warning" };
    default:
      return { label: t`No access`, icon: "close", color: "feedback-negative" };
  }
}

export function getTableStatusDisplay(status: TableStatus): ValueStatus {
  switch (status) {
    case "blocked":
      return { label: t`Blocked`, icon: "close", color: "feedback-negative" };
    case "filtered":
      return {
        label: t`Rows filtered`,
        icon: "permissions_limited",
        color: "core-brand",
      };
    case "full-access":
      return { label: t`Full access`, icon: "eye", color: "feedback-positive" };
  }
}

export function getCreateQueriesStatus(value: string): ValueStatus {
  switch (value) {
    case "query-builder-and-native":
      return {
        label: t`Query builder and native`,
        icon: "check",
        color: "feedback-positive",
      };
    case "query-builder":
      return {
        label: t`Query builder only`,
        icon: "permissions_limited",
        color: "feedback-warning",
      };
    default:
      return { label: t`No`, icon: "close", color: "feedback-negative" };
  }
}

export function getDownloadStatus(value: string): ValueStatus {
  switch (value) {
    case "one-million-rows":
      return {
        label: t`Up to 1 million rows`,
        icon: "check",
        color: "feedback-positive",
      };
    case "ten-thousand-rows":
      return {
        label: t`Up to 10,000 rows`,
        icon: "permissions_limited",
        color: "feedback-warning",
      };
    case "undecided":
      return {
        label: t`Can't be decided yet`,
        icon: "warning",
        color: "feedback-warning",
      };
    default:
      return {
        label: t`No downloads`,
        icon: "close",
        color: "feedback-negative",
      };
  }
}
