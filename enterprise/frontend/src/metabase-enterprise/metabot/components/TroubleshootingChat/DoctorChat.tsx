import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { AIProviderConfigurationModal } from "metabase/metabot/components/AIProviderConfigurationModal";
import { AIProviderConfigurationNotice } from "metabase/metabot/components/AIProviderConfigurationNotice";
import { MetabotChatEditor } from "metabase/metabot/components/MetabotChat/MetabotChatEditor";
import { MetabotConversationHistory } from "metabase/metabot/components/MetabotChat/MetabotConversationHistory";
import { MetabotMessagesPane } from "metabase/metabot/components/MetabotChat/MetabotMessagesPane";
import { useMetabotAgent } from "metabase/metabot/hooks";
import type { MetabotAgentId } from "metabase/metabot/state";
import type { SuggestionModel } from "metabase/rich_text_editing/tiptap/extensions/shared/types";
import { useSetting } from "metabase/settings";
import { SettingsSection } from "metabase/settings-components";
import { ActionIcon, Flex, Group, Icon, Stack, Tooltip } from "metabase/ui";

import S from "./DoctorChat.module.css";

// The conversations of the doctor agent go to the doctor profile (see
// `conversationDefaultsByAgentId`).
const DOCTOR_AGENT_ID: MetabotAgentId = "doctor";
// A mention sends the name and the id of the database in the message.
const SUGGESTION_MODELS: SuggestionModel[] = ["database"];
// The chat is on this page, so the Metabot sidebar must stay closed.
const REQUEST_OPTIONS = { preventOpenSidebar: true } as const;

/**
 * The chat with the doctor (the `doctor` Metabot profile) on Admin > Help.
 * It has its own agent, so its own draft and its own saved conversations.
 */
export function DoctorChat() {
  const metabotName = useSetting("metabot-name");
  // The backend gives all the Metabot permissions to a superuser, and only a
  // superuser sees this chat, so the provider configuration is the only check.
  const isConfigured = !!useSetting("llm-metabot-configured?");
  const [
    isAiProviderModalOpen,
    { open: openAiProviderModal, close: closeAiProviderModal },
  ] = useDisclosure(false);

  const {
    prompt,
    setPrompt,
    promptInputRef,
    profile,
    messages,
    conversationId,
    retryMessage,
    continueResponse,
    isDoingScience,
    debugMode,
    submitInput,
    cancelRequest,
    refreshConversation,
    createNewConversation,
    loadConversation,
  } = useMetabotAgent(DOCTOR_AGENT_ID);

  const hasMessages = messages.length > 0;

  return (
    <SettingsSection
      title={t`Troubleshoot with ${metabotName}`}
      description={t`${metabotName} reads the status of this instance with read-only tools to find the cause of a problem, and changes nothing. What you type and what it reads go to the AI provider of this instance.`}
    >
      <Stack gap="md">
        {isConfigured && (
          <Group justify="flex-end" gap="sm">
            <Tooltip label={t`New conversation`} position="bottom">
              <ActionIcon
                variant="subtle"
                onClick={createNewConversation}
                aria-label={t`New conversation`}
                data-testid="metabot-new-conversation"
              >
                <Icon c="text-primary" name="edit_document_outlined" />
              </ActionIcon>
            </Tooltip>
            <MetabotConversationHistory
              profileId={profile}
              activeConversationId={conversationId}
              onConversationSelect={loadConversation}
            />
          </Group>
        )}
        {hasMessages && (
          <MetabotMessagesPane
            className={S.messagesContainer}
            messages={messages}
            conversationId={conversationId}
            isDoingScience={isDoingScience}
            debug={debugMode}
            agentId={DOCTOR_AGENT_ID}
            size="md"
            onRetryMessage={retryMessage}
            onContinueMessage={
              continueResponse && (() => continueResponse(REQUEST_OPTIONS))
            }
            onRefreshConversation={refreshConversation}
          />
        )}
        <Flex
          bd="1px solid border-neutral"
          bdrs="sm"
          pr="0.75rem"
          className={S.inputContainer}
        >
          {isConfigured ? (
            <MetabotChatEditor
              ref={promptInputRef}
              value={prompt}
              onChange={setPrompt}
              onSubmit={() => submitInput(prompt, REQUEST_OPTIONS)}
              onStop={cancelRequest}
              isResponding={isDoingScience}
              placeholder={t`Describe the problem that you see on this instance`}
              suggestionConfig={{ suggestionModels: SUGGESTION_MODELS }}
            />
          ) : (
            <AIProviderConfigurationNotice
              p="0.75rem"
              featureName={metabotName}
              inline
              onConfigureAi={openAiProviderModal}
            />
          )}
        </Flex>
      </Stack>
      <AIProviderConfigurationModal
        opened={isAiProviderModalOpen}
        onClose={closeAiProviderModal}
      />
    </SettingsSection>
  );
}
