import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { AIProviderConfigurationModal } from "metabase/metabot/components/AIProviderConfigurationModal";
import { AIProviderConfigurationNotice } from "metabase/metabot/components/AIProviderConfigurationNotice";
import { MetabotChatComposer } from "metabase/metabot/components/MetabotChat/MetabotChatComposer";
import { MetabotChatEditor } from "metabase/metabot/components/MetabotChat/MetabotChatEditor";
import { MetabotConversationActions } from "metabase/metabot/components/MetabotChat/MetabotConversationActions";
import { MetabotMessagesPane } from "metabase/metabot/components/MetabotChat/MetabotMessagesPane";
import { useMetabotAgent } from "metabase/metabot/hooks";
import type { MetabotAgentId } from "metabase/metabot/state";
import type { SuggestionModel } from "metabase/rich_text_editing/tiptap/extensions/shared/types";
import { useSetting } from "metabase/settings";
import { SettingsSection } from "metabase/settings-components";
import { Flex, Group, Stack, Text } from "metabase/ui";

import S from "./DoctorChat.module.css";

// The conversations of the doctor agent go to the doctor profile (see
// `conversationDefaultsByAgentId`).
const DOCTOR_AGENT_ID: MetabotAgentId = "doctor";
// A mention sends the name and the id of the database in the message.
const SUGGESTION_MODELS: SuggestionModel[] = ["database"];

/**
 * The chat with the doctor (the `doctor` Metabot profile) on Admin > Help.
 * It has its own agent, so its own draft and its own saved conversations.
 */
export function DoctorChat() {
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
    messages,
    conversationId,
    retryMessage,
    continueResponse,
    isDoingScience,
    debugMode,
    longChatNotice,
    isContextWindowFull,
    submitInput,
    cancelRequest,
    refreshConversation,
    createNewConversation,
  } = useMetabotAgent(DOCTOR_AGENT_ID);

  const hasMessages = messages.length > 0;

  return (
    <SettingsSection
      title={t`Get help from an AI assistant`}
      description={t`The AI assistant will look at the state of your instance and its content to help find the cause of a problem. It will not change any settings or content. Your messages and the information the assistant reads, including some of your data, will be sent to your AI provider.`}
    >
      <Stack gap="md">
        {isConfigured && (
          <Group justify="flex-end" gap="sm">
            <MetabotConversationActions agentId={DOCTOR_AGENT_ID} />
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
            onContinueMessage={continueResponse}
            onRefreshConversation={refreshConversation}
          />
        )}
        <MetabotChatComposer
          longChatNotice={longChatNotice}
          isContextWindowFull={isContextWindowFull}
          onNewChat={createNewConversation}
        >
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
                onSubmit={() => submitInput(prompt)}
                onStop={cancelRequest}
                isResponding={isDoingScience}
                placeholder={t`Describe the problem that you see on this instance`}
                suggestionConfig={{ suggestionModels: SUGGESTION_MODELS }}
              />
            ) : (
              <AIProviderConfigurationNotice
                p="0.75rem"
                featureName={t`the AI assistant`}
                inline
                onConfigureAi={openAiProviderModal}
              />
            )}
          </Flex>
        </MetabotChatComposer>
        {isConfigured && (
          <Text fz="sm" c="text-secondary" ta="center">
            {t`The AI assistant isn't perfect. Double-check results.`}
          </Text>
        )}
      </Stack>
      <AIProviderConfigurationModal
        opened={isAiProviderModalOpen}
        onClose={closeAiProviderModal}
      />
    </SettingsSection>
  );
}
