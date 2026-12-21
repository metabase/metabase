import { useClipboard } from "@mantine/hooks";
import cx from "classnames";
import type { ReactNode } from "react";
import { Fragment, forwardRef, useCallback, useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { useToast } from "metabase/common/hooks";
import { MetabotManagedProviderLimitActions } from "metabase/metabot/components/MetabotManagedProviderLimit";
import type { MetabotProfileId } from "metabase/metabot/constants";
import {
  type MetabotAgentDataPartMessage,
  type MetabotAgentId,
  type MetabotAgentTurnDisplayError,
  type MetabotAgentTurnError,
  type MetabotDataPart,
  type MetabotDebugToolCallMessage,
  type MetabotIncompleteMessageStatus,
  type MetabotMessage,
  type MetabotMessagePart,
  type MetabotMessageStatus,
  forkConversation,
  getIncompleteTurnMessage,
  getIncompleteTurnReason,
  getMetabotName,
  isChainOfThoughtMessage,
  isContextFullError,
  isTextPart,
} from "metabase/metabot/state";
import { useDispatch, useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Button,
  Card,
  Flex,
  type FlexProps,
  Icon,
  Text,
  Tooltip,
} from "metabase/ui";
import type { IconName, MetabotFeedback } from "metabase-types/api";

import { useSubmitMetabotFeedbackMutation } from "../../api";
import { AIMarkdown } from "../AIMarkdown/AIMarkdown";

import { AgentDataPart } from "./MetabotAgentDataPart";
import { AgentToolCallPart } from "./MetabotAgentToolCallPart";
import {
  MetabotChainOfThought,
  isChainOfThoughtShown,
} from "./MetabotChainOfThought";
import Styles from "./MetabotChat.module.css";
import { MetabotFeedbackModal } from "./MetabotFeedbackModal";
import { MetabotReplyDuration } from "./MetabotReplyDuration";
import { MetabotResponseLoader } from "./MetabotResponseLoader";
import { hasMessageStatusRow } from "./status-row";

const isUserVisibleDataPart = (part: MetabotDataPart): boolean =>
  match(part)
    .with({ type: "data-todo_list" }, () => true)
    .with({ type: "data-transform_suggestion" }, () => true)
    .with({ type: "data-navigate_to" }, () => true)
    .with({ type: "data-code_edit" }, () => true)
    .with({ type: "data-generated_entity" }, () => true)
    .with({ type: "data-entity_saved" }, () => true)
    .with({ type: "data-dashboard_saved" }, () => true)
    .with({ type: "data-adhoc_viz" }, () => false)
    .with({ type: "data-static_viz" }, () => false)
    .with({ type: "data-research_plan_update" }, () => false)
    .exhaustive();

const isUserVisibleAgentDataPart = (
  part: MetabotAgentDataPartMessage,
): boolean =>
  match(part)
    .with({ part: { type: "data-code_edit" } }, ({ metadata }) => {
      return metadata?.codeEditBuffer?.source.database_id != null;
    })
    .otherwise(({ part }) => isUserVisibleDataPart(part));

const isUserVisiblePart = (part: MetabotMessagePart): boolean =>
  match(part)
    .with({ type: "text" }, () => true)
    .with({ type: "data_part" }, (part) => isUserVisibleAgentDataPart(part))
    .with({ type: "tool_call" }, () => false)
    .with({ type: "chain_of_thought" }, () => true)
    .exhaustive();

const useMessageText = (message: MetabotMessage) =>
  useMemo(
    () =>
      message.parts
        .filter(isTextPart)
        .map((part) => part.message)
        .join("\n\n"),
    [message.parts],
  );

export const PartContainer = ({
  chatRole,
  className,
  ...props
}: FlexProps & {
  chatRole: MetabotMessage["role"];
}) => (
  <Flex
    className={cx(
      Styles.messageContainer,
      chatRole === "user"
        ? Styles.messageContainerUser
        : Styles.messageContainerAgent,
      className,
    )}
    data-message-role={chatRole}
    direction="column"
    {...props}
  />
);

const CopyAction = ({ text }: { text: string }) => {
  const clipboard = useClipboard({ timeout: 2000 });

  if (!text) {
    return null;
  }

  return (
    <Tooltip label={clipboard.copied ? t`Copied!` : t`Copy`}>
      <ActionIcon
        variant="subtle"
        size="sm"
        data-testid="metabot-chat-message-copy"
        onClick={() => clipboard.copy(text)}
      >
        <Icon name="copy" size="0.9rem" c="icon-primary" />
      </ActionIcon>
    </Tooltip>
  );
};

interface UserMessageProps extends Omit<FlexProps, "onCopy"> {
  message: MetabotMessage;
  hideActions: boolean;
  extraActions?: ReactNode;
  size: "md" | "lg";
}

export const UserMessage = ({
  message,
  className,
  hideActions,
  extraActions,
  size,
  ...props
}: UserMessageProps) => {
  const text = useMessageText(message);

  return (
    <PartContainer
      chatRole="user"
      data-testid="metabot-chat-message"
      {...props}
    >
      {text && (
        <AIMarkdown
          className={cx(Styles.message, Styles.messageUser)}
          singleNewlinesAreParagraphs
          size={size}
        >
          {text}
        </AIMarkdown>
      )}

      <Flex className={Styles.messageActions}>
        {!hideActions && <CopyAction text={text} />}
        {extraActions}
      </Flex>
    </PartContainer>
  );
};

interface FeedbackButtonProps {
  disabled: boolean;
  icon: IconName;
  iconSize: string;
  onClick: () => void;
  hasBeenClicked: boolean;
}

const FeedbackButton = forwardRef<HTMLButtonElement, FeedbackButtonProps>(
  function FeedbackButton(
    { disabled, icon, iconSize, onClick, hasBeenClicked, ...props },
    ref,
  ) {
    return (
      <ActionIcon
        variant="subtle"
        onClick={onClick}
        disabled={disabled}
        size="sm"
        {...props}
        ref={ref}
      >
        <Icon
          name={icon}
          size={iconSize}
          c={hasBeenClicked ? "core-brand" : "icon-primary"}
        />
      </ActionIcon>
    );
  },
);

/**
 * Renders content beside one rendered row of a message, as the sibling before
 * that row. `part` is absent for a user message, which is one row, and for the
 * status row of an agent message.
 */
type RenderPartAside = (
  message: MetabotMessage,
  part?: MetabotMessagePart,
) => ReactNode;

/** Renders content for the right edge of a tool call row. */
type RenderToolCallRightSection = (
  part: MetabotDebugToolCallMessage,
) => ReactNode;

type AgentPartProps = {
  part: MetabotMessagePart;
  externalId?: string;
  fromSnapshot?: boolean;
  debug: boolean;
  readonly: boolean;
  conversationId: string;
  isStreaming: boolean;
  supportsReasoning: boolean;
  onInternalLinkClick?: (link: string) => void;
  onToolCallSelect?: (part: MetabotDebugToolCallMessage) => void;
  renderToolCallRightSection?: RenderToolCallRightSection;
  size: "md" | "lg";
  chartsAsLinks?: boolean;
};

const AgentPart = ({
  part,
  externalId,
  fromSnapshot,
  debug,
  readonly,
  conversationId,
  isStreaming,
  supportsReasoning,
  onInternalLinkClick,
  onToolCallSelect,
  renderToolCallRightSection,
  size,
  chartsAsLinks,
}: AgentPartProps) =>
  match(part)
    .with({ type: "text" }, (p) => (
      <AIMarkdown
        className={Styles.message}
        onInternalLinkClick={onInternalLinkClick}
        isStreaming={isStreaming}
        size={size}
      >
        {p.message}
      </AIMarkdown>
    ))
    .with({ type: "data_part" }, (p) => (
      <AgentDataPart
        dataPart={p}
        externalId={externalId}
        fromSnapshot={fromSnapshot}
        debug={debug}
        readonly={readonly}
        conversationId={conversationId}
        size={size}
        chartsAsLinks={chartsAsLinks}
      />
    ))
    .with({ type: "tool_call" }, (p) => (
      <AgentToolCallPart
        part={p}
        onSelect={onToolCallSelect}
        rightSection={renderToolCallRightSection?.(p)}
      />
    ))
    .with({ type: "chain_of_thought" }, (p) => (
      <MetabotChainOfThought
        conversationId={conversationId}
        part={p}
        supportsReasoning={supportsReasoning}
      />
    ))
    .exhaustive();

interface AgentMessageProps extends Omit<FlexProps, "onCopy"> {
  message: MetabotMessage;
  debug: boolean;
  readonly: boolean;
  conversationId: string;
  /** The profile of a conversation that is not in the Metabot state. */
  profileId?: MetabotProfileId;
  onRetry?: () => void;
  onContinue?: () => void;
  onRefreshConversation?: () => void;
  setFeedbackMessage?: (data: { messageId: string; positive: boolean }) => void;
  submittedFeedback: "positive" | "negative" | undefined;
  onInternalLinkClick?: (link: string) => void;
  hideActions?: boolean;
  extraActions?: ReactNode;
  isStreaming?: boolean;
  supportsReasoning?: boolean;
  onFork?: (messageId: string) => void;
  isForking?: boolean;
  onToolCallSelect?: (part: MetabotDebugToolCallMessage) => void;
  renderPartAside?: RenderPartAside;
  renderToolCallRightSection?: RenderToolCallRightSection;
  size: "md" | "lg";
  chartsAsLinks?: boolean;
}

type MessageActionsProps = {
  message: MetabotMessage;
  canGiveFeedback: boolean;
  canFork: boolean;
  isForking?: boolean;
  submittedFeedback: "positive" | "negative" | undefined;
  setFeedbackMessage?: (data: { messageId: string; positive: boolean }) => void;
  onRetry?: () => void;
  onFork?: (messageId: string) => void;
  extraActions?: ReactNode;
};

const MessageActions = ({
  message,
  canGiveFeedback,
  canFork,
  isForking,
  submittedFeedback,
  setFeedbackMessage,
  onRetry,
  onFork,
  extraActions,
}: MessageActionsProps) => {
  const messageId = message.externalId ?? "";
  const text = useMessageText(message);
  const actions: ReactNode[] = [];

  if (text) {
    actions.push(<CopyAction key="copy" text={text} />);
  }

  if (canGiveFeedback && setFeedbackMessage) {
    actions.push(
      <Tooltip key="positive-feedback" label={t`Give positive feedback`}>
        <FeedbackButton
          data-testid="metabot-chat-message-thumbs-up"
          icon="thumbs_up"
          iconSize="0.9rem"
          hasBeenClicked={submittedFeedback === "positive"}
          disabled={!!submittedFeedback}
          onClick={() => setFeedbackMessage({ messageId, positive: true })}
        />
      </Tooltip>,
      <Tooltip key="negative-feedback" label={t`Give negative feedback`}>
        <FeedbackButton
          data-testid="metabot-chat-message-thumbs-down"
          icon="thumbs_down"
          iconSize="0.9rem"
          hasBeenClicked={submittedFeedback === "negative"}
          disabled={!!submittedFeedback}
          onClick={() => setFeedbackMessage({ messageId, positive: false })}
        />
      </Tooltip>,
    );
  }

  if (onRetry) {
    actions.push(
      <Tooltip key="retry" label={t`Retry`}>
        <ActionIcon
          variant="subtle"
          onClick={onRetry}
          size="sm"
          data-testid="metabot-chat-message-retry"
        >
          <Icon name="revert" size="0.9rem" c="icon-primary" />
        </ActionIcon>
      </Tooltip>,
    );
  }

  if (extraActions) {
    actions.push(<Fragment key="extra-actions">{extraActions}</Fragment>);
  }

  if (canFork && onFork) {
    actions.push(
      <Tooltip key="fork" label={t`Fork conversation`}>
        <ActionIcon
          variant="subtle"
          size="sm"
          data-testid="metabot-chat-message-fork"
          loading={isForking}
          disabled={isForking}
          onClick={() => onFork(messageId)}
        >
          <Icon name="git_branch" size="0.9rem" c="icon-primary" />
        </ActionIcon>
      </Tooltip>,
    );
  }

  if (actions.length === 0) {
    return null;
  }

  return (
    <Flex className={Styles.messageActions} align="center">
      {actions}
    </Flex>
  );
};

const useMetabotName = (
  conversationId: string,
  profileId: MetabotProfileId | undefined,
) => useSelector((state) => getMetabotName(state, conversationId, profileId));

export const AgentMessage = ({
  message,
  debug,
  readonly,
  conversationId,
  profileId,
  onRetry,
  onContinue,
  onRefreshConversation,
  setFeedbackMessage,
  submittedFeedback,
  onInternalLinkClick,
  hideActions = false,
  extraActions,
  isStreaming = false,
  supportsReasoning = true,
  onFork,
  isForking,
  onToolCallSelect,
  renderPartAside,
  renderToolCallRightSection,
  size,
  chartsAsLinks,
  ...props
}: AgentMessageProps) => {
  const metabotName = useMetabotName(conversationId, profileId);
  const messageId = message.externalId ?? "";
  const isFailed =
    message.status.type === "errored" || message.status.type === "aborted";
  const canActOnMessage = !readonly && !!messageId;

  const visibleParts = debug
    ? message.parts
    : message.parts.filter(isUserVisiblePart);
  // the action bar belongs on the reply's final rendered content, and only once
  // the reply has stopped growing
  const lastContentIndex = visibleParts.findLastIndex(
    (part) => !isChainOfThoughtMessage(part),
  );
  const actionsIndex = isStreaming || hideActions ? -1 : lastContentIndex;

  // one duration per reply, from the server; the conversation monitor shows its
  // own timing, and a stopped reply has no end the server reported
  const hidesDuration =
    isStreaming || readonly || message.status.type === "aborted";
  const shownElapsedMs = hidesDuration ? undefined : message.elapsedMs;
  const showDuration = shownElapsedMs != null;
  const duration = shownElapsedMs != null && (
    <MetabotReplyDuration elapsedMs={shownElapsedMs} />
  );
  // the duration belongs under the last part that renders: a settled chain of
  // thought with only hidden steps renders nothing
  const lastShownIndex = visibleParts.findLastIndex(
    (part) =>
      !isChainOfThoughtMessage(part) ||
      isChainOfThoughtShown(part, supportsReasoning),
  );
  const endsWithContent = lastShownIndex === lastContentIndex;
  const durationIndex = showDuration && endsWithContent ? lastContentIndex : -1;

  const actions = (
    <MessageActions
      message={message}
      canGiveFeedback={canActOnMessage && !!setFeedbackMessage}
      canFork={canActOnMessage && !isFailed}
      isForking={isForking}
      submittedFeedback={submittedFeedback}
      setFeedbackMessage={setFeedbackMessage}
      onRetry={onRetry}
      onFork={onFork}
      extraActions={extraActions}
    />
  );

  const status = (
    <MessageStatus
      status={message.status}
      metabotName={metabotName}
      debug={debug}
      onRetry={onRetry}
      onContinue={onContinue}
      onRefreshConversation={onRefreshConversation}
    />
  );
  const needsStatusRow = hasMessageStatusRow(
    message.status,
    visibleParts.length,
  );
  // a reply that ends with a chain of thought gets its duration after it; a
  // reply that shows none of its work gets none, as when the turn failed
  // before its first step or after only hidden steps
  const showLoneDuration =
    showDuration && lastShownIndex !== -1 && !endsWithContent;
  const showActionsInStatusRow =
    needsStatusRow && !isStreaming && !hideActions && actionsIndex === -1;

  return (
    <>
      {visibleParts.map((part, index) => (
        <Fragment key={part.id}>
          {renderPartAside?.(message, part)}
          <PartContainer
            chatRole="agent"
            data-testid="metabot-chat-message"
            {...props}
          >
            <AgentPart
              part={part}
              externalId={message.externalId}
              fromSnapshot={message.fromSnapshot}
              debug={debug}
              readonly={readonly}
              conversationId={conversationId}
              isStreaming={isStreaming && index === visibleParts.length - 1}
              supportsReasoning={supportsReasoning}
              onInternalLinkClick={onInternalLinkClick}
              onToolCallSelect={onToolCallSelect}
              renderToolCallRightSection={renderToolCallRightSection}
              size={size}
              chartsAsLinks={chartsAsLinks}
            />
            {index === durationIndex && duration}
            {index === actionsIndex && actions}
          </PartContainer>
        </Fragment>
      ))}
      {showLoneDuration && (
        <PartContainer chatRole="agent" data-testid="metabot-chat-message">
          {duration}
        </PartContainer>
      )}
      {needsStatusRow && (
        <>
          {renderPartAside?.(message)}
          <PartContainer chatRole="agent" data-testid="metabot-chat-message">
            {status}
            {showActionsInStatusRow && actions}
          </PartContainer>
        </>
      )}
    </>
  );
};

const AgentTurnAlert = ({
  variant,
  message,
  cta,
  footer,
  debugDetails,
}: {
  variant: "error" | "info";
  message: string;
  cta?: ReactNode;
  footer?: ReactNode;
  debugDetails?: MetabotAgentTurnError;
}) => (
  <Flex
    direction="column"
    gap="xxs"
    p="sm"
    bd="1px solid var(--mb-color-border-neutral)"
    bdrs="xs"
    data-testid="metabot-chat-message-turn-alert"
    bg="background_page-primary"
  >
    <Flex align="center" gap="sm">
      <Icon
        name={variant === "error" ? "warning" : "info"}
        c={variant === "error" ? "feedback-negative" : "text-secondary"}
        size="1rem"
        flex="0 0 auto"
      />
      <Text c="text-secondary" size="sm" flex="1">
        {message}
      </Text>
      {cta}
    </Flex>
    {debugDetails && (
      <Card
        bdrs="xxs"
        ml="xl"
        p="sm"
        withBorder
        shadow="none"
        c="text-secondary"
        fz="xs"
        ff="monospace"
        style={{ whiteSpace: "pre-wrap", wordBreak: "break-word" }}
        data-testid="metabot-chat-message-turn-alert-debug"
      >
        {JSON.stringify(debugDetails, null, 2)}
      </Card>
    )}
    {footer && <Box ml="xl">{footer}</Box>}
  </Flex>
);

const AgentErroredTurnAlert = ({
  error,
  display,
  debug,
  onRefreshConversation,
}: {
  error: MetabotAgentTurnError;
  display?: MetabotAgentTurnDisplayError;
  debug: boolean;
  onRefreshConversation?: () => void;
}) => {
  const isOutOfSync = error.type === "conversation_out_of_sync";

  return (
    <AgentTurnAlert
      variant="error"
      message={display?.message ?? t`Something went wrong`}
      cta={
        isOutOfSync && onRefreshConversation ? (
          <Button
            size="sm"
            onClick={onRefreshConversation}
            data-testid="metabot-chat-message-refresh"
          >
            {t`Refresh`}
          </Button>
        ) : undefined
      }
      footer={
        error.type === "metabase_ai_managed_locked" && (
          <MetabotManagedProviderLimitActions inline />
        )
      }
      debugDetails={debug ? error : undefined}
    />
  );
};

const MessageStatus = ({
  status,
  metabotName,
  debug,
  onRetry,
  onContinue,
  onRefreshConversation,
}: {
  status: MetabotMessageStatus;
  metabotName: string;
  debug: boolean;
  onRetry?: () => void;
  onContinue?: () => void;
  onRefreshConversation?: () => void;
}) =>
  match(status)
    .with({ type: "done" }, () => null)
    .with({ type: "streaming" }, () => null)
    .with({ type: "errored" }, (o) => (
      <AgentErroredTurnAlert
        error={o.error}
        display={o.display}
        debug={debug}
        onRefreshConversation={onRefreshConversation}
      />
    ))
    .with({ type: "aborted" }, () => (
      <AbortedTurnAlert
        metabotName={metabotName}
        debug={debug}
        onRetry={onRetry}
      />
    ))
    .with({ type: "incomplete" }, (status) => (
      <IncompleteTurnAlert
        status={status}
        metabotName={metabotName}
        onContinue={onContinue}
      />
    ))
    .with({ type: "in_progress" }, () => <MetabotResponseLoader />)
    .exhaustive();

const AbortedTurnAlert = ({
  metabotName,
  debug,
  onRetry,
}: {
  metabotName: string;
  debug: boolean;
  onRetry?: () => void;
}) => {
  return (
    <AgentTurnAlert
      variant="info"
      message={t`Response from ${metabotName} was interrupted`}
      cta={
        !debug && onRetry ? (
          <Button
            size="sm"
            onClick={onRetry}
            data-testid="metabot-chat-message-retry"
          >
            {t`Retry`}
          </Button>
        ) : null
      }
    />
  );
};

const IncompleteTurnAlert = ({
  status,
  metabotName,
  onContinue,
}: {
  status: MetabotIncompleteMessageStatus;
  metabotName: string;
  onContinue?: () => void;
}) => {
  const message = getIncompleteTurnMessage(
    getIncompleteTurnReason(status),
    metabotName,
  );
  return (
    <AgentTurnAlert
      variant="info"
      message={message}
      cta={
        onContinue ? (
          <Button
            size="sm"
            onClick={() => onContinue()}
            data-testid="metabot-chat-message-continue"
          >
            {t`Continue`}
          </Button>
        ) : null
      }
    />
  );
};

export const Messages = ({
  messages,
  onRetryMessage,
  onContinueMessage,
  onRefreshConversation,
  isDoingScience,
  supportsReasoning = true,
  debug,
  readonly = false,
  agentId,
  conversationId,
  profileId,
  onInternalLinkClick,
  getExtraActions,
  renderAfterMessage,
  renderPartAside,
  renderToolCallRightSection,
  onToolCallSelect,
  size,
  chartsAsLinks = false,
}: {
  messages: MetabotMessage[];
  onRetryMessage?: (messageId: string) => void;
  onContinueMessage?: () => void;
  onRefreshConversation?: () => void;
  isDoingScience: boolean;
  supportsReasoning?: boolean;
  debug: boolean;
  readonly?: boolean;
  agentId?: MetabotAgentId;
  conversationId: string;
  /** The profile of a conversation that is not in the Metabot state. */
  profileId?: MetabotProfileId;
  onInternalLinkClick?: (navigateToPath: string) => void;
  getExtraActions?: (messageId: string) => ReactNode;
  renderAfterMessage?: (message: MetabotMessage) => ReactNode;
  renderPartAside?: RenderPartAside;
  renderToolCallRightSection?: RenderToolCallRightSection;
  onToolCallSelect?: (message: MetabotDebugToolCallMessage) => void;
  size: "md" | "lg";
  /** Show generated charts as links that open them, not as inline charts. */
  chartsAsLinks?: boolean;
}) => {
  const dispatch = useDispatch();
  const [sendToast] = useToast();
  const metabotName = useMetabotName(conversationId, profileId);
  const [forkingMessageId, setForkingMessageId] = useState<string | null>(null);

  const handleFork = useCallback(
    async (messageId: string) => {
      if (!agentId || isDoingScience) {
        return;
      }
      setForkingMessageId(messageId);
      try {
        await dispatch(
          forkConversation({ agentId, conversationId, messageId }),
        ).unwrap();
        sendToast({ icon: "check", message: t`Conversation forked` });
      } catch {
        sendToast({
          variant: "negative",
          message: t`Failed to fork conversation`,
        });
      } finally {
        setForkingMessageId(null);
      }
    },
    [dispatch, agentId, conversationId, sendToast, isDoingScience],
  );

  const [feedbackState, setFeedbackState] = useState<{
    submitted: Record<string, "positive" | "negative" | undefined>;
    modal: { messageId: string; positive: boolean } | undefined;
  }>({
    submitted: {},
    modal: undefined,
  });

  const [submitMetabotFeedback] = useSubmitMetabotFeedbackMutation();

  const submitFeedback = async (metabotFeedback: MetabotFeedback) => {
    const { message_id, positive } = metabotFeedback;

    try {
      await submitMetabotFeedback(metabotFeedback).unwrap();
      sendToast({ icon: "check", message: t`Feedback submitted` });

      setFeedbackState((prevState) => ({
        submitted: {
          ...prevState.submitted,
          [message_id]: positive ? "positive" : "negative",
        },
        modal: undefined,
      }));
    } catch (error) {
      sendToast({ variant: "negative", message: t`Failed to submit feedback` });
    }
  };

  return (
    <>
      {messages.map((message, index) => {
        const isLastMessage = index === messages.length - 1;
        const externalId = message.externalId ?? "";

        return (
          <Fragment key={message.id}>
            {message.role === "agent" ? (
              <AgentMessage
                message={message}
                debug={debug}
                readonly={readonly}
                conversationId={conversationId}
                profileId={profileId}
                isStreaming={isDoingScience && isLastMessage}
                onRetry={
                  isLastMessage &&
                  onRetryMessage &&
                  !isContextFullError(message)
                    ? () => onRetryMessage(message.id)
                    : undefined
                }
                onContinue={isLastMessage ? onContinueMessage : undefined}
                onRefreshConversation={onRefreshConversation}
                setFeedbackMessage={(data) =>
                  setFeedbackState((prev) => ({ ...prev, modal: data }))
                }
                submittedFeedback={
                  externalId ? feedbackState.submitted[externalId] : undefined
                }
                extraActions={getExtraActions?.(message.id)}
                onFork={
                  agentId && !readonly && !isDoingScience
                    ? handleFork
                    : undefined
                }
                isForking={!!externalId && forkingMessageId === externalId}
                onInternalLinkClick={onInternalLinkClick}
                supportsReasoning={supportsReasoning}
                onToolCallSelect={onToolCallSelect}
                renderPartAside={renderPartAside}
                renderToolCallRightSection={renderToolCallRightSection}
                size={size}
                chartsAsLinks={chartsAsLinks}
              />
            ) : (
              <>
                {renderPartAside?.(message)}
                <UserMessage
                  message={message}
                  hideActions={isDoingScience && isLastMessage}
                  extraActions={getExtraActions?.(message.id)}
                  size={size}
                />
              </>
            )}
            {renderAfterMessage?.(message)}
          </Fragment>
        );
      })}

      {feedbackState.modal && (
        <MetabotFeedbackModal
          {...feedbackState.modal}
          metabotName={metabotName}
          onClose={() =>
            setFeedbackState((prev) => ({ ...prev, modal: undefined }))
          }
          onSubmit={submitFeedback}
        />
      )}
    </>
  );
};
