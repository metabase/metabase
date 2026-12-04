import { t } from "ttag";

import type { ColorName } from "metabase/ui/colors/types";
import type { IconName } from "metabase-types/api";

import type { TableStatus } from "./explain";

export type ValueStatus = {
  label: string;
  /** A status without an icon says nothing either way, and is dimmed */
  icon?: IconName;
  color?: ColorName;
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
    case "sandboxed":
      return {
        label: t`Row and column security`,
        icon: "permissions_limited",
        color: "core-brand",
      };
    case "impersonated":
      return {
        label: t`Impersonated`,
        icon: "database",
        color: "feedback-warning",
      };
    case "no-self-service":
      return {
        label: t`No self-service (Deprecated)`,
        icon: "eye_crossed_out",
        color: "accent5",
      };
    case "can-view":
      return { label: t`Can view`, icon: "eye", color: "feedback-positive" };
  }
}

export function getNotFilteredStatus(): ValueStatus {
  return { label: t`Not filtered`, icon: "info", color: "text-secondary" };
}

/** A group's View data, in the words of the permissions page */
export function getViewDataStatus(value: string): ValueStatus {
  switch (value) {
    case "blocked":
      return getTableStatusDisplay("blocked");
    case "legacy-no-self-service":
      return getTableStatusDisplay("no-self-service");
    default:
      return getTableStatusDisplay("can-view");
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
    default:
      return {
        label: t`No downloads`,
        icon: "close",
        color: "feedback-negative",
      };
  }
}

/** A download whose answer depends on Run, with Run's own word and icon for it */
export function getCannotTellStatus(): ValueStatus {
  return { label: t`Can't tell`, icon: "question", color: "text-secondary" };
}

/** A group's or a table's Download results, in the words of the permissions page */
export function getDownloadResultsStatus(value: string): ValueStatus {
  switch (value) {
    case "one-million-rows":
      return { label: t`1 million rows`, icon: "1m", color: "accent7" };
    case "ten-thousand-rows":
      return { label: t`10 thousand rows`, icon: "10k", color: "accent7" };
    default:
      return { label: t`No`, icon: "close", color: "feedback-negative" };
  }
}
