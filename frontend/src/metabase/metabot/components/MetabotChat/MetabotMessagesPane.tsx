import type { ComponentProps, ReactNode } from "react";

import { Box } from "metabase/ui";

import type { MetabotAgentId } from "../../state";
import { METABOT_HOVER_CARD_BOUNDARY_ATTR } from "../MetabotHoverCard";

import Styles from "./MetabotChat.module.css";
import { Messages } from "./MetabotChatMessage";
import { useScrollManager } from "./hooks";

type MessagesProps = ComponentProps<typeof Messages>;

type MetabotMessagesPaneProps = Pick<
  MessagesProps,
  | "messages"
  | "conversationId"
  | "isDoingScience"
  | "debug"
  | "size"
  | "chartsAsLinks"
  | "supportsReasoning"
  | "onRetryMessage"
  | "onContinueMessage"
  | "onRefreshConversation"
> & {
  /**
   * Required, so that a chat cannot lose the actions that need it (such as
   * "Fork conversation") by omission. `undefined` turns these actions off.
   */
  agentId: MetabotAgentId | undefined;
  /**
   * The class of the scroll container. It must give the container a height
   * that does not depend on its content (for example `height: 100%` or a
   * fixed height). The filler fills the container below the latest turn, so
   * with only a `max-height` the container grows to its limit.
   */
  className: string;
  /** Shown in the scroll container when there is nothing to show yet. */
  emptyState?: ReactNode;
};

/**
 * The scrolling list of the messages of a Metabot conversation. It scrolls
 * each new user message to the top, and keeps the space below the latest turn
 * free for the reply.
 */
export function MetabotMessagesPane({
  className,
  emptyState,
  ...messagesProps
}: MetabotMessagesPaneProps) {
  const { messages, conversationId, isDoingScience } = messagesProps;
  const hasMessages = messages.length > 0;
  const { scrollContainerRef, fillerRef } = useScrollManager(
    hasMessages,
    conversationId,
  );

  return (
    <Box
      ref={scrollContainerRef}
      className={className}
      data-testid="metabot-chat-messages"
      {...{ [METABOT_HOVER_CARD_BOUNDARY_ATTR]: "" }}
    >
      {hasMessages || isDoingScience ? (
        // `useScrollManager` reads the messages and the filler as the
        // children of the first child of the scroll container.
        <Box
          className={Styles.messages}
          data-testid="metabot-chat-inner-messages"
        >
          <Messages {...messagesProps} />
          {/* filler - height gets set via ref mutation */}
          <div ref={fillerRef} data-testid="metabot-message-filler" />
        </Box>
      ) : (
        emptyState
      )}
    </Box>
  );
}
