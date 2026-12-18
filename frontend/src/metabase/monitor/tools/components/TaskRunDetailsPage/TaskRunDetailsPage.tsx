import cx from "classnames";
import { t } from "ttag";

import { useGetTaskRunQuery } from "metabase/api";
import { CopyButton } from "metabase/common/components/CopyButton";
import { DateTime } from "metabase/common/components/DateTime";
import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { LoadingSkeleton } from "metabase/common/components/Skeletons";
import AdminS from "metabase/css/admin.module.css";
import CS from "metabase/css/core/index.css";
import { MonitorHeaderTitle } from "metabase/monitor/components/MonitorHeaderTitle";
import { MonitorMain } from "metabase/monitor/components/MonitorLayout";
import { MonitorPageContent } from "metabase/monitor/components/MonitorPageContent";
import { useNavigate, useParams } from "metabase/router";
import {
  Anchor,
  Box,
  Flex,
  Grid,
  Skeleton,
  Stack,
  Text,
  Tooltip,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import type { Task } from "metabase-types/api";

import {
  formatTaskRunEntityType,
  formatTaskRunType,
  getEntityUrl,
  renderTaskRunCounters,
} from "../../utils";
import { DetailRowsSkeleton } from "../DetailRowsSkeleton";
import { MonitorBackLink } from "../MonitorBackLink";
import { TaskRunStatusBadge } from "../TaskRunStatusBadge";
import { TaskStatusBadge } from "../TaskStatusBadge";

import S from "./TaskRunDetailsPage.module.css";

export const TaskRunDetailsPage = () => {
  const { runId } = useParams();
  const { data: taskRun, error } = useGetTaskRunQuery(Number(runId));
  const navigate = useNavigate();

  const onClickTask = (task: Task) => {
    navigate(Urls.monitorTaskDetails(task.id));
  };

  if (error) {
    return <LoadingAndErrorWrapper error={error} />;
  }

  if (!taskRun) {
    return <TaskRunDetailsPageSkeleton />;
  }

  return (
    <Flex h="100%" wrap="nowrap">
      <MonitorMain gap="xl">
        <MonitorBackLink to={Urls.monitorTasksRuns()} label={t`Back to Runs`} />

        <MonitorPageContent className={S.content}>
          <Grid>
            <Grid.Col span={{ base: 12, lg: "content" }} maw="50%">
              <MonitorHeaderTitle mb="lg">{t`Run details`}</MonitorHeaderTitle>
              <Stack gap="sm">
                <Flex gap="lg">
                  <Text fw="bold" w={120}>{t`ID`}</Text>
                  <Text>{taskRun.id}</Text>
                </Flex>
                <Flex gap="lg">
                  <Text fw="bold" w={120}>{t`Run type`}</Text>
                  <Text>{formatTaskRunType(taskRun.run_type)}</Text>
                </Flex>
                <Flex gap="lg">
                  <Text fw="bold" w={120}>{t`Entity type`}</Text>
                  <Text>{formatTaskRunEntityType(taskRun.entity_type)}</Text>
                </Flex>
                <Flex gap="lg" align="baseline">
                  <Text fw="bold" w={120}>{t`Entity`}</Text>
                  <Anchor
                    component={Link}
                    to={getEntityUrl(
                      taskRun.entity_type,
                      taskRun.entity_id,
                      taskRun.entity_name ?? undefined,
                    )}
                  >
                    {taskRun.entity_name ?? taskRun.entity_id}
                  </Anchor>
                </Flex>
                <Flex gap="lg" align="center">
                  <Text fw="bold" w={120}>{t`Status`}</Text>
                  <TaskRunStatusBadge taskRun={taskRun} />
                </Flex>
                <Flex gap="lg">
                  <Text fw="bold" w={120}>{t`Started at`}</Text>
                  <Tooltip label={taskRun.started_at}>
                    <DateTime
                      value={taskRun.started_at}
                      unit="minute"
                      data-testid="started-at"
                    />
                  </Tooltip>
                  <CopyButton value={taskRun.started_at} />
                </Flex>
                <Flex gap="lg">
                  <Text fw="bold" w={120}>{t`Ended at`}</Text>
                  {taskRun.ended_at ? (
                    <>
                      <Tooltip label={taskRun.ended_at}>
                        <DateTime
                          value={taskRun.ended_at}
                          unit="minute"
                          data-testid="ended-at"
                        />
                      </Tooltip>
                      <CopyButton value={taskRun.ended_at} />
                    </>
                  ) : (
                    EMPTY_CELL_PLACEHOLDER
                  )}
                </Flex>
                <Flex gap="lg">
                  <Text fw="bold" w={120}>{t`Task count`}</Text>
                  <Text>{renderTaskRunCounters(taskRun)}</Text>
                </Flex>
              </Stack>
            </Grid.Col>

            <Grid.Col span={{ base: 12, lg: "auto" }}>
              <MonitorHeaderTitle mb="lg">{t`Associated tasks`}</MonitorHeaderTitle>
              <table
                className={cx(AdminS.ContentTable)}
                data-testid="task-run-tasks-table"
              >
                <thead>
                  <tr>
                    <Box component="th" w={200}>{t`Task`}</Box>
                    <th>{t`Status`}</th>
                  </tr>
                </thead>
                <tbody>
                  {taskRun.tasks.length === 0 && (
                    <tr>
                      <td colSpan={2}>
                        <Flex
                          c="text-secondary"
                          justify="center"
                        >{t`No tasks`}</Flex>
                      </td>
                    </tr>
                  )}
                  {taskRun.tasks.map((task) => (
                    <tr
                      key={task.id}
                      className={CS.cursorPointer}
                      data-testid="task-run-task"
                      onClick={() => onClickTask(task)}
                    >
                      <td className={CS.textBold}>{task.task}</td>
                      <td>
                        <TaskStatusBadge task={task} size="md" />
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </Grid.Col>
          </Grid>
        </MonitorPageContent>
      </MonitorMain>
    </Flex>
  );
};

const ASSOCIATED_TASK_ROWS_COUNT = 4;

const TaskRunDetailsPageSkeleton = () => (
  <Flex h="100%" wrap="nowrap">
    <MonitorMain gap="xl">
      <MonitorBackLink to={Urls.monitorTasksRuns()} label={t`Back to Runs`} />
      <MonitorPageContent className={S.content}>
        <LoadingSkeleton>
          <Grid>
            <Grid.Col span={{ base: 12, lg: "content" }} maw="50%">
              <MonitorHeaderTitle mb="lg">{t`Run details`}</MonitorHeaderTitle>
              <DetailRowsSkeleton
                labels={[
                  t`ID`,
                  t`Run type`,
                  t`Entity type`,
                  t`Entity`,
                  t`Status`,
                  t`Started at`,
                  t`Ended at`,
                  t`Task count`,
                ]}
              />
            </Grid.Col>
            <Grid.Col span={{ base: 12, lg: "auto" }}>
              <MonitorHeaderTitle mb="lg">{t`Associated tasks`}</MonitorHeaderTitle>
              <Stack gap="lg">
                {Array.from(
                  { length: ASSOCIATED_TASK_ROWS_COUNT },
                  (_, index) => (
                    <Flex key={index} align="center" gap="md">
                      <Box w={200}>
                        <Skeleton h={12} w="75%" radius="xs" />
                      </Box>
                      <Skeleton h={20} w={72} radius="xl" />
                    </Flex>
                  ),
                )}
              </Stack>
            </Grid.Col>
          </Grid>
        </LoadingSkeleton>
      </MonitorPageContent>
    </MonitorMain>
  </Flex>
);
