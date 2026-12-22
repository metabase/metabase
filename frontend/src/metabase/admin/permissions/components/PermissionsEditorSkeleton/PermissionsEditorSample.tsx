import type { ReactNode } from "react";
import { t } from "ttag";
import _ from "underscore";

import {
  DATA_PERMISSION_OPTIONS,
  type PermissionEditorEntity,
  type PermissionOption,
  type PermissionSectionConfig,
  getShouldShowTransformPermissions,
} from "metabase/permissions";
import {
  PLUGIN_ADVANCED_PERMISSIONS,
  PLUGIN_FEATURE_LEVEL_PERMISSIONS,
} from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { DataPermission, DataPermissionType } from "metabase-types/api";

import { PermissionsEditorContent } from "../PermissionsEditor/PermissionsEditorContent";

import S from "./PermissionsEditorSample.module.css";

/** A typical number of rows, for an editor whose rows aren't known yet. */
const SAMPLE_ROW_NAMES = [
  "Xxxxxxxxxx",
  "Xxxxxxxxxxxxxx",
  "Xxxxxxxxx",
  "Xxxxxxx",
  "Xxxxxxxxxxxx",
];

/** As long as a typical "12 people" label. */
const SAMPLE_MEMBER_COUNT = "00 xxxxxx";

/** The kinds of the feature-level columns, in the order they're shown. */
const FEATURE_COLUMN_TYPES = [
  DataPermissionType.DOWNLOAD,
  DataPermissionType.DATA_MODEL,
  DataPermissionType.DETAILS,
  DataPermissionType.TRANSFORMS,
];

type SampleColumn = {
  name: string;
  hint?: ReactNode;
  type: DataPermissionType;
  option: PermissionOption;
};

function getSamplePermission({
  type,
  option,
}: SampleColumn): PermissionSectionConfig {
  return {
    permission: DataPermission.VIEW_DATA,
    type,
    value: option.value,
    isDisabled: false,
    disabledTooltip: null,
    options: [option],
  };
}

type PermissionsEditorSampleProps = {
  /** The editor's heading, as in "Permissions for". */
  title: string;
  /** The group or database the editor is for, when it's known. */
  subject?: string;
  /** Whether the heading has a group's member count below it. */
  hasMemberCount?: boolean;
  /** The heading of the column of row names. */
  entityColumnName: string;
  /** The rows' names, when they're known. Typical ones are drawn without. */
  rowNames?: string[];
  /** Whether the row names link to a more granular view. */
  areRowsLinks?: boolean;
  /** Shown above the heading, as in the loaded editor. */
  preHeaderContent?: ReactNode;
};

/**
 * The data permissions editor rendered from sample data alone, with as many
 * rows and columns as the loaded editor will have, for a measured skeleton to
 * stand in for it with.
 */
export function PermissionsEditorSample({
  title,
  subject,
  hasMemberCount = false,
  entityColumnName,
  rowNames = SAMPLE_ROW_NAMES,
  areRowsLinks = false,
  preHeaderContent,
}: PermissionsEditorSampleProps) {
  const showTransformPermissions = useSelector(
    getShouldShowTransformPermissions,
  );
  const showViewData = PLUGIN_ADVANCED_PERMISSIONS.shouldShowViewDataColumn;
  const featureColumns = PLUGIN_FEATURE_LEVEL_PERMISSIONS.getDataColumns({
    subject: "schemas",
    showTransformPermissions,
  });
  const permissionColumns: SampleColumn[] = [
    ...(showViewData
      ? [
          {
            name: t`View data`,
            type: DataPermissionType.ACCESS,
            option: DATA_PERMISSION_OPTIONS.unrestricted,
          },
        ]
      : []),
    {
      name: t`Create queries`,
      type: DataPermissionType.NATIVE,
      option: DATA_PERMISSION_OPTIONS.queryBuilderAndNative,
    },
    ...featureColumns.map((column, index) => ({
      ...column,
      type: FEATURE_COLUMN_TYPES[index] ?? DataPermissionType.TRANSFORMS,
      option: DATA_PERMISSION_OPTIONS.no,
    })),
  ];

  const entities: PermissionEditorEntity[] = rowNames.map((name, index) => ({
    id: index,
    name,
    canSelect: areRowsLinks,
    permissions: permissionColumns.map(getSamplePermission),
  }));

  return (
    <div className={S.root}>
      <PermissionsEditorContent
        title={title}
        breadcrumbs={subject != null ? [{ text: subject }] : null}
        description={hasMemberCount ? SAMPLE_MEMBER_COUNT : undefined}
        filterPlaceholder={t`Search`}
        columns={[{ name: entityColumnName }, ...permissionColumns]}
        entities={entities}
        preHeaderContent={preHeaderContent}
        onBreadcrumbsItemSelect={_.noop}
        onChange={_.noop}
      />
    </div>
  );
}
