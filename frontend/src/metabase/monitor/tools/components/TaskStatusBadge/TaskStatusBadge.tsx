import { Badge, type BadgeProps } from "metabase/ui";
import type { Task } from "metabase-types/api";

import { formatTaskStatus, getTaskStatusColor } from "../../utils";

type TaskStatusProps = {
  task: Task;
  size?: BadgeProps["size"];
};

export const TaskStatusBadge = ({ task, size = "lg" }: TaskStatusProps) => (
  <Badge color={getTaskStatusColor(task.status)} size={size} variant="light">
    {formatTaskStatus(task.status)}
  </Badge>
);
