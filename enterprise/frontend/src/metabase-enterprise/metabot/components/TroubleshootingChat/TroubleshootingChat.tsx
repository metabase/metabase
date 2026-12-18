import { Suspense } from "react";
import { t } from "ttag";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { useRetryableLazy } from "metabase/common/hooks/use-retryable-lazy";
import { getUserIsAdmin } from "metabase/current-user";
import { useMetabotEnabledEmbeddingAware } from "metabase/metabot/hooks";
import { useSelector } from "metabase/redux";
import { Button, Group, Text } from "metabase/ui";

import { loadDoctorChat } from "./lazy";

function DoctorChatErrorFallback({ onRetry }: { onRetry: () => void }) {
  return (
    <Group gap="sm">
      <Text c="text-secondary">{t`The troubleshooting chat could not load.`}</Text>
      <Button variant="subtle" onClick={onRetry}>
        {t`Try again`}
      </Button>
    </Group>
  );
}

/**
 * The troubleshooting chat on Admin > Help, or nothing.
 *
 * Only a superuser sees it, because the doctor profile refuses other users.
 * A user with the Monitoring application permission can also open
 * Admin > Help. It is hidden when Metabot is turned off (`metabot-enabled?`,
 * or `embedded-metabot-enabled?` in an iframe or the SDK, both also false when
 * `ai-features-enabled?` is false), because the backend then refuses each turn.
 *
 * When the chat fails to load or to render, only the chat shows an error with
 * a retry; the rest of Admin > Help stays.
 */
export function TroubleshootingChat() {
  const isAdmin = useSelector(getUserIsAdmin);
  const isMetabotEnabled = useMetabotEnabledEmbeddingAware({
    requireConfiguration: false,
  });
  const {
    Component: LazyDoctorChat,
    attempt,
    retry,
  } = useRetryableLazy(loadDoctorChat);

  if (!isAdmin || !isMetabotEnabled) {
    return null;
  }

  const ErrorFallback = () => <DoctorChatErrorFallback onRetry={retry} />;

  return (
    <ErrorBoundary key={attempt} errorComponent={ErrorFallback}>
      <Suspense fallback={null}>
        <LazyDoctorChat />
      </Suspense>
    </ErrorBoundary>
  );
}
