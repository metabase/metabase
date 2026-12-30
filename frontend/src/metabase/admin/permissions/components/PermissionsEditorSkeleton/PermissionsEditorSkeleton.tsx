import type { ComponentProps } from "react";

import { MeasuredSkeleton } from "metabase/common/components/Skeletons";

import EditorS from "../PermissionsEditor/PermissionsEditor.module.css";

import { PermissionsEditorSample } from "./PermissionsEditorSample";

type PermissionsEditorSkeletonProps = ComponentProps<
  typeof PermissionsEditorSample
>;

/**
 * The data permissions editor while its permissions load: its heading, search
 * box and table, with as many rows and columns as it's about to show.
 */
export function PermissionsEditorSkeleton(
  props: PermissionsEditorSkeletonProps,
) {
  return (
    <MeasuredSkeleton className={EditorS.PermissionsEditorRoot}>
      <PermissionsEditorSample {...props} />
    </MeasuredSkeleton>
  );
}
