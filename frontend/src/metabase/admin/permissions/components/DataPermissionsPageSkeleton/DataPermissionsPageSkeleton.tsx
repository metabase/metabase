import { t } from "ttag";
import _ from "underscore";

import { MeasuredSkeleton } from "metabase/common/components/Skeletons";
import type { ITreeNodeItem } from "metabase/common/components/tree/types";
import { PermissionsSidebar } from "metabase/permissions";
import { useMaybeLocation } from "metabase/router";
import type { IconName } from "metabase-types/api";

import EditorS from "../PermissionsEditor/PermissionsEditor.module.css";
import { PermissionsEditorEmptyState } from "../PermissionsEditor/PermissionsEditorEmptyState";
import { PermissionsEditorSample } from "../PermissionsEditorSkeleton";

import S from "./DataPermissionsPageSkeleton.module.css";

/** Typical lengths for the sidebar's list, before its items are known. */
const SAMPLE_ITEM_NAMES = [
  "Xxxxxxxxxx",
  "Xxxxxxxxxxxxxx",
  "Xxxxxxxxx",
  "Xxxxxxx",
  "Xxxxxxxxxxxx",
  "Xxxxxxxxxxx",
];

const getSampleItems = (icon: IconName): ITreeNodeItem[] =>
  SAMPLE_ITEM_NAMES.map((name, index) => ({ id: index, name, icon }));

/**
 * The data permissions page while its groups, databases and permissions load:
 * the sidebar of groups or databases, and the editor of the one selected, or
 * the prompt to select one.
 */
export function DataPermissionsPageSkeleton() {
  const pathname = useMaybeLocation()?.pathname ?? "";
  const isDatabaseFocus = pathname.includes("/data/database");
  const hasSelection = /\/data\/(group|database)\/\d+/.test(pathname);

  return (
    <MeasuredSkeleton className={S.root}>
      <PermissionsSidebar
        entityGroups={[getSampleItems(isDatabaseFocus ? "database" : "group")]}
        entityViewFocus={isDatabaseFocus ? "database" : "group"}
        filterPlaceholder={
          isDatabaseFocus ? t`Search for a database` : t`Search for a group`
        }
        onSelect={_.noop}
        onEntityChange={_.noop}
      />
      {hasSelection ? (
        <div className={EditorS.PermissionsEditorRoot}>
          <PermissionsEditorSample
            title={
              isDatabaseFocus ? t`Permissions for` : t`Permissions for the `
            }
            subject="Xxxxxxxxx"
            hasMemberCount={!isDatabaseFocus}
            entityColumnName={
              isDatabaseFocus ? t`Group name` : t`Database name`
            }
            areRowsLinks={!isDatabaseFocus}
          />
        </div>
      ) : (
        <PermissionsEditorEmptyState
          icon={isDatabaseFocus ? "database" : "group"}
          message={
            isDatabaseFocus
              ? t`Select a database to see group permissions`
              : t`Select a group to see its data permissions`
          }
        />
      )}
    </MeasuredSkeleton>
  );
}
