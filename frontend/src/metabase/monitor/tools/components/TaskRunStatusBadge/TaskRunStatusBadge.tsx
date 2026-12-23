import { Badge, type BadgeProps } from "metabase/ui";
import type { TaskRun } from "metabase-types/api";

import { formatTaskRunStatus, getTaskRunStatusColor } from "../../utils";

type TaskRunStatusBadgeProps = {
  taskRun: TaskRun;
  size?: BadgeProps["size"];
};

export const TaskRunStatusBadge = ({
  taskRun,
  size = "lg",
}: TaskRunStatusBadgeProps) => (
  <Badge
    color={getTaskRunStatusColor(taskRun.status)}
    size={size}
    variant="light"
  >
    {formatTaskRunStatus(taskRun.status)}
  </Badge>
);
