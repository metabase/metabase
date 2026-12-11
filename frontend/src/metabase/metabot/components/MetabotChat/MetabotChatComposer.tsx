import type { ReactNode } from "react";

import type { MetabotLongChatNoticeVariant } from "../../state";

import { MetabotLongChatNotice } from "./MetabotLongChatNotice";

type MetabotChatComposerProps = {
  longChatNotice: MetabotLongChatNoticeVariant | undefined;
  isContextWindowFull: boolean;
  /** Without it, the chat shows no notice. */
  onNewChat?: () => void;
  /** The input box of the chat. */
  children: ReactNode;
};

/**
 * The input area under the messages of a Metabot chat. It warns when the
 * conversation comes near the context limit, and it hides the input box when
 * the context window is full, because each next turn would fail.
 */
export function MetabotChatComposer({
  longChatNotice,
  isContextWindowFull,
  onNewChat,
  children,
}: MetabotChatComposerProps) {
  return (
    <>
      {longChatNotice && onNewChat && (
        <MetabotLongChatNotice variant={longChatNotice} onNewChat={onNewChat} />
      )}
      {!isContextWindowFull && children}
    </>
  );
}
