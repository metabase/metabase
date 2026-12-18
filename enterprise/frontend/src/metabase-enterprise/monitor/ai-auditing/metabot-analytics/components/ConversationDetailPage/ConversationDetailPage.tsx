import { useElementSize } from "@mantine/hooks";
import { Fragment, useEffect, useMemo, useRef, useState } from "react";
import { t } from "ttag";

import {
  skipToken,
  useGetAdhocQueryMetadataQuery,
  useGetDatabaseQuery,
} from "metabase/api";
import { CodeEditor } from "metabase/common/components/CodeEditor";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import {
  LoadingSkeleton,
  TextSkeleton,
} from "metabase/common/components/Skeletons";
import {
  AgentMessage,
  Messages,
} from "metabase/metabot/components/MetabotChat/MetabotChatMessage";
import { getIssueTypeLabel } from "metabase/metabot/components/MetabotChat/feedback-issue-types";
import { useBranchableMessages } from "metabase/metabot/hooks";
import { isTextPart } from "metabase/metabot/state";
import type {
  MetabotDebugToolCallMessage,
  MetabotMessage,
} from "metabase/metabot/state/types";
import { convertSlackMessage } from "metabase/metabot/utils/slack-mrkdwn";
import {
  useMetadataProvider,
  useQuestionFromCardBuilder,
} from "metabase/metadata-store";
import { MonitorMain } from "metabase/monitor/components/MonitorLayout";
import { Sidebar } from "metabase/monitor/components/MonitorLayout/Sidebar";
import { Notebook } from "metabase/querying/notebook/components/Notebook";
import { useSelector } from "metabase/redux";
import { useParams } from "metabase/router";
import { getSetting } from "metabase/settings";
import {
  Badge,
  Box,
  Button,
  Card,
  Flex,
  Icon,
  SimpleGrid,
  Skeleton,
  Stack,
  Text,
  Title,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { question as ML_getUrl } from "metabase/urls/questions";
import { formatNumber } from "metabase/utils/formatting";
import { formatDurationLong } from "metabase/utils/formatting/duration";
import { checkNotNull } from "metabase/utils/types";
import { getUserName } from "metabase/utils/user";
import { useGetMetabotAnalyticsConversationQuery } from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/api";
import { InfoTooltip } from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/components/InfoTooltip";
import type {
  ConversationDetail,
  ConversationFeedback,
  GeneratedQuery,
  LlmCallTiming,
} from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/types";
import * as Lib from "metabase-lib";
import type { DatasetQuery, VisualizationDisplay } from "metabase-types/api";

import { ConversationDownloadButton } from "./ConversationDownloadButton";
import { ConversationHeader } from "./ConversationHeader";
import {
  LlmCallRow,
  TimelineEntry,
  ToolCallRowTiming,
} from "./ConversationTimeline";
import TimelineS from "./ConversationTimeline.module.css";
import { ForkBoundary } from "./ForkBoundary";
import { ToolCallDetailsSidebar } from "./ToolCallDetailsSidebar";
import {
  type TimelineRow,
  getLlmCallRowKey,
  getLlmCallsByRowKey,
  getReplyEndRowKey,
  getTimelinePassRow,
  getTimelineRowKey,
  getTimelineRows,
} from "./timeline";

const SLACK_PROFILE_IDS = ["slackbot", "slack"];

function normalizeMessages(conversation: ConversationDetail | undefined) {
  const messages = conversation?.messages ?? [];
  if (!SLACK_PROFILE_IDS.includes(conversation?.profile_id ?? "")) {
    return messages;
  }
  return messages.map((message) => ({
    ...convertSlackMessage(message),
    parent_message_id: message.parent_message_id,
  }));
}

export function ConversationDetailPage() {
  const params = useParams();
  // The route always matches with a :convoId segment.
  const convoId = checkNotNull(params.convoId);
  const { ref: containerRef, width: containerWidth } = useElementSize();
  const [selectedToolCall, setSelectedToolCall] =
    useState<MetabotDebugToolCallMessage | null>(null);

  useEffect(() => {
    setSelectedToolCall(null);
  }, [convoId]);

  // The element that opened the sidebar, so focus can return to it on close.
  const triggerElementRef = useRef<HTMLElement | null>(null);
  const handleToolCallSelect = (message: MetabotDebugToolCallMessage) => {
    const isClosing = selectedToolCall?.id === message.id;
    if (!isClosing) {
      const active = document.activeElement;
      triggerElementRef.current = active instanceof HTMLElement ? active : null;
    }
    setSelectedToolCall(isClosing ? null : message);
  };

  const handleSidebarClose = () => {
    setSelectedToolCall(null);
    triggerElementRef.current?.focus();
  };

  // `currentData` so another conversation's data isn't shown while this one loads
  const {
    currentData: conversation,
    isFetching,
    error,
  } = useGetMetabotAnalyticsConversationQuery(convoId, {
    refetchOnMountOrArgChange: true,
  });
  const isLoading = isFetching && conversation == null;

  const conversationMessages = useMemo(
    () => normalizeMessages(conversation),
    [conversation],
  );

  const { messages, getExtraActions } =
    useBranchableMessages(conversationMessages);

  const timings = conversation?.timings;
  const toolCallTimingByCallId = useMemo(
    () =>
      new Map(
        timings
          ?.flatMap((timing) => timing.tool_calls)
          .map((toolCall) => [toolCall.call_id, toolCall]),
      ),
    [timings],
  );
  const selectedToolCallTiming = selectedToolCall
    ? toolCallTimingByCallId.get(selectedToolCall.id)
    : undefined;
  const timelineRows = useMemo(
    () =>
      conversation
        ? getTimelineRows(messages, conversation)
        : new Map<string, TimelineRow>(),
    [messages, conversation],
  );
  const llmCallsByRowKey = useMemo(
    () =>
      conversation
        ? getLlmCallsByRowKey(messages, conversation)
        : new Map<string, LlmCallTiming[]>(),
    [messages, conversation],
  );

  if (isLoading) {
    return (
      <MonitorMain>
        <ConversationDetailSkeleton />
      </MonitorMain>
    );
  }

  if (error) {
    return (
      <MonitorMain>
        <LoadingAndErrorWrapper error={error} />
      </MonitorMain>
    );
  }

  if (!conversation) {
    return null;
  }

  const {
    uncached_tokens,
    cache_read_tokens,
    message_count,
    duration_ms,
    search_count,
    query_count,
    queries,
    feedback,
    fork_boundary_message_id,
    forked_from_conversation_id,
  } = conversation;

  const forkBoundaryHref = forked_from_conversation_id
    ? Urls.monitorAiAuditingConversationDetail(forked_from_conversation_id)
    : undefined;

  const forkBoundaryMessage = fork_boundary_message_id
    ? messages.findLast(
        (message) => message.externalId === fork_boundary_message_id,
      )
    : undefined;

  return (
    <Flex ref={containerRef} wrap="nowrap">
      <MonitorMain>
        <Box w="100%" maw={800} mx="auto">
          <Stack gap="xxl">
            <ConversationHeader
              conversation={conversation}
              actions={
                <ConversationDownloadButton
                  conversationId={conversation.conversation_id}
                />
              }
            />

            <SimpleGrid cols={3}>
              <StatCard
                label={t`Messages`}
                value={formatNumber(message_count)}
              />
              <StatCard
                label={t`Queries run`}
                value={formatNumber(query_count)}
              />
              <StatCard
                label={t`Searches`}
                value={formatNumber(search_count)}
              />
              <StatCard
                label={t`Tokens`}
                tooltip={t`Sum of input tokens and output tokens, without cached tokens.`}
                value={formatNumber(uncached_tokens)}
              />
              <StatCard
                label={t`Cached tokens`}
                tooltip={t`Cached input tokens. Not part of Tokens.`}
                value={formatNumber(cache_read_tokens)}
              />
              {duration_ms != null && (
                <StatCard
                  label={t`Time worked`}
                  tooltip={t`Time the server worked on the replies of this conversation.`}
                  value={formatDurationLong(duration_ms)}
                />
              )}
            </SimpleGrid>

            {feedback.length > 0 && (
              <Stack gap="lg">
                <Title order={3}>{t`Feedback`}</Title>
                <Stack gap="sm">
                  {feedback.map((item) => (
                    <FeedbackCard
                      key={item.id}
                      feedback={item}
                      messages={conversationMessages}
                      conversationId={convoId}
                    />
                  ))}
                </Stack>
              </Stack>
            )}

            <Stack gap="lg">
              <Flex align="baseline" justify="space-between">
                <Title order={3}>{t`Conversation`}</Title>
                {conversation.slack_permalink && (
                  <ExternalLink href={conversation.slack_permalink}>
                    {t`Open in Slack`}
                  </ExternalLink>
                )}
              </Flex>
              <Card
                withBorder
                shadow="none"
                p="xxl"
                className={TimelineS.transcript}
                data-testid="conversation-transcript"
              >
                <Messages
                  messages={messages}
                  size="md"
                  getExtraActions={getExtraActions}
                  isDoingScience={false}
                  debug
                  readonly
                  conversationId={convoId}
                  onToolCallSelect={handleToolCallSelect}
                  renderPartAside={(message, part) => {
                    const rowKey = getTimelineRowKey(message.id, part?.id);
                    const row = timelineRows.get(rowKey);
                    return (
                      <>
                        <LlmCallRows
                          messageId={message.id}
                          calls={llmCallsByRowKey.get(rowKey)}
                          timelineRows={timelineRows}
                        />
                        {row && <TimelineEntry row={row} />}
                      </>
                    );
                  }}
                  renderToolCallRightSection={(part) => {
                    const timing = toolCallTimingByCallId.get(part.id);
                    return timing && <ToolCallRowTiming timing={timing} />;
                  }}
                  renderAfterMessage={(message) => {
                    const endCalls = llmCallsByRowKey.get(
                      getReplyEndRowKey(message.id),
                    );
                    const lastEndCall = endCalls?.at(-1);
                    // The last row of the message, the one before the boundary.
                    const lastRow = timelineRows.get(
                      lastEndCall
                        ? getLlmCallRowKey(message.id, lastEndCall.id)
                        : getTimelineRowKey(message.id),
                    );
                    return (
                      <>
                        <LlmCallRows
                          messageId={message.id}
                          calls={endCalls}
                          timelineRows={timelineRows}
                        />
                        {message === forkBoundaryMessage && (
                          <>
                            {lastRow && (
                              <TimelineEntry
                                row={getTimelinePassRow(lastRow)}
                              />
                            )}
                            <Box className={TimelineS.content}>
                              <ForkBoundary href={forkBoundaryHref} />
                            </Box>
                          </>
                        )}
                      </>
                    );
                  }}
                />
              </Card>
            </Stack>

            {queries.length > 0 && (
              <Stack gap="lg">
                <Title order={3}>{t`Queries generated`}</Title>
                {queries.map((query) => (
                  <GeneratedQueryCard
                    key={
                      query.call_id ?? `${query.message_id}-${query.query_id}`
                    }
                    query={query}
                  />
                ))}
              </Stack>
            )}
          </Stack>
        </Box>
      </MonitorMain>
      {selectedToolCall && (
        <Sidebar containerWidth={containerWidth}>
          <ToolCallDetailsSidebar
            message={selectedToolCall}
            timing={selectedToolCallTiming}
            onClose={handleSidebarClose}
          />
        </Sidebar>
      )}
    </Flex>
  );
}

interface LlmCallRowsProps {
  messageId: string;
  calls: LlmCallTiming[] | undefined;
  timelineRows: Map<string, TimelineRow>;
}

/** The timeline entry and the content cell of each LLM call attempt. */
function LlmCallRows({ messageId, calls, timelineRows }: LlmCallRowsProps) {
  return calls?.map((call) => {
    const llmCallRow = timelineRows.get(getLlmCallRowKey(messageId, call.id));
    return (
      <Fragment key={call.id}>
        {llmCallRow && <TimelineEntry row={llmCallRow} />}
        <Box className={TimelineS.content}>
          <LlmCallRow call={call} />
        </Box>
      </Fragment>
    );
  });
}

/** A labelled stat. Without a `value`, shows a placeholder in its place. */
function StatCard({
  label,
  value,
  tooltip,
}: {
  label: string;
  value?: string;
  tooltip?: string;
}) {
  return (
    <Card withBorder shadow="none" p="lg">
      <Text size="sm" c="text-secondary">
        {label}
      </Text>
      <Flex align="center" gap="sm" mt="xxs">
        {value != null ? (
          <Title order={2}>{value}</Title>
        ) : (
          <Skeleton h={28} w={64} radius="xs" />
        )}
        {tooltip && <InfoTooltip label={tooltip} size={16} />}
      </Flex>
    </Card>
  );
}

function ConversationDetailSkeleton() {
  return (
    <LoadingSkeleton w="100%" maw={800} mx="auto" gap="xxl">
      <Skeleton h={12} w={240} radius="xs" />
      <Stack gap="sm">
        <Skeleton h={28} w="50%" radius="xs" />
        <Flex gap="xl">
          <Skeleton h={14} w={100} radius="xs" />
          <Skeleton h={14} w={100} radius="xs" />
          <Skeleton h={14} w={120} radius="xs" />
        </Flex>
      </Stack>
      <SimpleGrid cols={3}>
        <StatCard label={t`Messages`} />
        <StatCard label={t`Queries run`} />
        <StatCard label={t`Searches`} />
        <StatCard label={t`Tokens`} />
        <StatCard label={t`Cached tokens`} />
      </SimpleGrid>
      <Stack gap="lg">
        <Title order={3}>{t`Conversation`}</Title>
        <Card withBorder shadow="none" p="xxl">
          <Stack gap="xl">
            <Flex justify="flex-end">
              <Skeleton h={40} w="40%" radius="lg" />
            </Flex>
            <TextSkeleton lines={3} />
            <Flex justify="flex-end">
              <Skeleton h={40} w="30%" radius="lg" />
            </Flex>
            <TextSkeleton lines={4} />
          </Stack>
        </Card>
      </Stack>
    </LoadingSkeleton>
  );
}

function FeedbackCard({
  feedback,
  messages,
  conversationId,
}: {
  feedback: ConversationFeedback;
  messages: MetabotMessage[];
  conversationId: string;
}) {
  const agentResponse = useMemo(() => {
    const message = feedback.external_id
      ? messages.find(({ externalId }) => externalId === feedback.external_id)
      : undefined;
    return message
      ? { ...message, parts: message.parts.filter(isTextPart) }
      : undefined;
  }, [feedback.external_id, messages]);

  const submitterName = feedback.user
    ? getUserName(feedback.user) || null
    : null;

  return (
    <Card withBorder shadow="none" p="lg">
      <Stack gap="sm">
        <Flex gap="xxs" align="center">
          <Icon
            name={feedback.positive ? "thumbs_up" : "thumbs_down"}
            size={20}
            c="text-secondary"
          />
          <Text fw={700}>{feedback.positive ? t`Positive` : t`Negative`}</Text>
          {!feedback.positive && feedback.issue_type && (
            <Badge color="negative" ml="xxs" size="sm">
              {getIssueTypeLabel(feedback.issue_type)}
            </Badge>
          )}
        </Flex>
        {submitterName && (
          <Text size="sm" c="text-secondary">
            {t`Submitted by ${submitterName}`}
          </Text>
        )}
        {agentResponse && (
          <AgentMessage
            message={agentResponse}
            size="md"
            debug={false}
            readonly
            hideActions
            conversationId={conversationId}
            submittedFeedback={undefined}
            bg="background_page-secondary"
            p="lg"
            bd="1px solid var(--mb-color-border-neutral)"
            bdrs="1rem"
          />
        )}
        {feedback.freeform_feedback && (
          <Text>{feedback.freeform_feedback}</Text>
        )}
      </Stack>
    </Card>
  );
}

export function GeneratedQueryCard({ query }: { query: GeneratedQuery }) {
  if (query.query_type === "notebook" && query.mbql) {
    return (
      <NotebookGeneratedQueryCard mbql={query.mbql} display={query.display} />
    );
  }
  return <SqlGeneratedQueryCard query={query} />;
}

function SqlGeneratedQueryCard({ query }: { query: GeneratedQuery }) {
  const buildQuestion = useQuestionFromCardBuilder();

  const { data: database } = useGetDatabaseQuery(
    query.database_id != null ? { id: query.database_id } : skipToken,
  );
  const metadataProvider = useMetadataProvider(database?.id ?? null);

  const runUrl = useMemo(() => {
    if (database == null || !query.sql) {
      return null;
    }
    const nativeQuery = Lib.nativeQuery(
      database.id,
      metadataProvider,
      query.sql,
    );
    const question = buildQuestion({
      display: "table",
      visualization_settings: {},
      dataset_query: Lib.toJsQuery(nativeQuery),
    }).setType("question");
    return ML_getUrl(question);
  }, [buildQuestion, database, metadataProvider, query.sql]);

  return (
    <Card withBorder shadow="none" p="lg">
      <Stack gap="sm">
        <Flex justify="space-between" align="center" gap="sm">
          <Text
            size="lg"
            fw={700}
            style={{ flex: "1 1 auto", minWidth: 0, overflowWrap: "anywhere" }}
          >
            {t`SQL query`}
          </Text>
          {runUrl && (
            <Button
              component="a"
              href={runUrl}
              target="_blank"
              rel="noreferrer"
              variant="filled"
              leftSection={<Icon name="play_outlined" aria-hidden />}
              style={{ flexShrink: 0 }}
            >
              {t`Run`}
            </Button>
          )}
        </Flex>
        <CodeEditor value={query.sql ?? ""} language="sql" readOnly />
        {query.tables.length > 0 && (
          <Text size="sm" c="text-secondary">
            <Text span fw={700}>{t`Tables: `}</Text>
            {query.tables.join(", ")}
          </Text>
        )}
      </Stack>
    </Card>
  );
}

// Gate the Notebook mount on metadata loading: DataStep's local `isOpened`
// state is initialized once at mount from `!table`, so if we render before the
// source table resolves the data picker pops open and never closes itself
// (see frontend/src/metabase/querying/notebook/components/DataStep/DataStep.tsx).
function NotebookGeneratedQueryCard({
  mbql,
  display,
}: {
  mbql: DatasetQuery;
  display: VisualizationDisplay | null;
}) {
  const { isLoading, isError } = useGetAdhocQueryMetadataQuery(
    mbql.database != null ? mbql : skipToken,
  );
  const buildQuestion = useQuestionFromCardBuilder();
  const reportTimezone = useSelector((state) =>
    getSetting(state, "report-timezone-long"),
  );

  const question = useMemo(() => {
    const q = buildQuestion({
      display: display ?? "table",
      visualization_settings: {},
      dataset_query: mbql,
    }).setType("question");
    return display ? q.lockDisplay() : q;
  }, [buildQuestion, mbql, display]);

  if (isLoading) {
    return (
      <Card withBorder shadow="none" p={{ base: "lg", sm: "xxl" }}>
        <LoadingSkeleton gap="lg">
          <Flex justify="space-between" align="center" gap="sm">
            <Skeleton h={18} w="50%" radius="xs" />
            <Skeleton h={40} w={80} radius="sm" />
          </Flex>
          {Array.from({ length: 2 }, (_, index) => (
            <Stack key={index} gap="sm">
              <Skeleton h={12} w={80} radius="xs" />
              <Skeleton h={56} radius="md" />
            </Stack>
          ))}
        </LoadingSkeleton>
      </Card>
    );
  }

  if (isError || mbql.database == null) {
    return (
      <Card withBorder shadow="none" p="lg">
        <CodeEditor
          value={JSON.stringify(mbql, null, 2)}
          language="json"
          readOnly
        />
      </Card>
    );
  }

  const title = question.generateQueryDescription() || t`Notebook query`;
  const runUrl = ML_getUrl(question);

  return (
    <Card
      withBorder
      shadow="none"
      p={{ base: "lg", sm: "xxl" }}
      pb="sm"
      style={{ overflowX: "auto" }}
    >
      <Stack gap="lg">
        <Flex justify="space-between" align="center" gap="sm">
          <Text
            size="lg"
            fw={700}
            style={{ flex: "1 1 auto", minWidth: 0, overflowWrap: "anywhere" }}
          >
            {title}
          </Text>
          <Button
            component="a"
            href={runUrl}
            target="_blank"
            rel="noreferrer"
            variant="filled"
            leftSection={<Icon name="play_outlined" aria-hidden />}
            style={{ flexShrink: 0 }}
          >
            {t`Run`}
          </Button>
        </Flex>
        <Box mx={{ base: "-lg", sm: "-xxl" }} my={{ base: "-lg", sm: "-xxl" }}>
          <Notebook
            question={question}
            isDirty={false}
            isRunnable={false}
            isResultDirty={false}
            reportTimezone={reportTimezone}
            hasVisualizeButton={false}
            updateQuestion={noopUpdateQuestion}
            readOnly
          />
        </Box>
      </Stack>
    </Card>
  );
}

function noopUpdateQuestion(): Promise<void> {
  return Promise.resolve();
}
