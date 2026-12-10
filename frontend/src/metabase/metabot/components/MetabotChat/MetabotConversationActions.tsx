import { t } from "ttag";

import { listTag } from "metabase/api/tags";
import { useDispatch } from "metabase/redux";
import { ActionIcon, Icon, Tooltip } from "metabase/ui";

import { metabotApi } from "../../api";
import { isHistoryEnabledProfile } from "../../constants";
import { useMetabotAgent } from "../../hooks";
import type { MetabotAgentId } from "../../state";

import { MetabotConversationHistory } from "./MetabotConversationHistory";

/**
 * The "New conversation" button of a Metabot chat, and the list of its saved
 * conversations when its profile keeps them.
 */
export function MetabotConversationActions({
  agentId,
}: {
  agentId: MetabotAgentId;
}) {
  const metabot = useMetabotAgent(agentId);
  const dispatch = useDispatch();

  const handleNewConversation = () => {
    metabot.createNewConversation();
    dispatch(
      metabotApi.util.invalidateTags([listTag("metabot-prompt-suggestions")]),
    );
  };

  return (
    <>
      <Tooltip label={t`New conversation`} position="bottom">
        <ActionIcon
          variant="subtle"
          onClick={handleNewConversation}
          aria-label={t`New conversation`}
          data-testid="metabot-new-conversation"
        >
          <Icon c="text-primary" name="edit_document_outlined" size={16} />
        </ActionIcon>
      </Tooltip>
      {isHistoryEnabledProfile(metabot.profile) && (
        <MetabotConversationHistory
          profileId={metabot.profile}
          activeConversationId={metabot.conversationId}
          onConversationSelect={metabot.loadConversation}
        />
      )}
    </>
  );
}
