import { Suspense, lazy } from "react";

import { getUserIsAdmin } from "metabase/current-user";
import { useMetabotEnabledEmbeddingAware } from "metabase/metabot/hooks";
import { useSelector } from "metabase/redux";

// The plugin registry holds this component from boot. The chat reaches the
// prompt editor, and through it the whole tiptap and prosemirror stack, so it
// loads in its own chunk when an admin opens Admin > Help.
const LazyDoctorChat = lazy(() =>
  import(/* webpackChunkName: "metabot-doctor-chat" */ "./DoctorChat").then(
    ({ DoctorChat }) => ({ default: DoctorChat }),
  ),
);

/**
 * The troubleshooting chat on Admin > Help, or nothing.
 *
 * Only a superuser sees it, because the doctor profile refuses other users.
 * A user with the Monitoring application permission can also open
 * Admin > Help. It is hidden when `metabot-enabled?` is false (also when
 * `ai-features-enabled?` is false), because the backend then refuses each turn.
 */
export function TroubleshootingChat() {
  const isAdmin = useSelector(getUserIsAdmin);
  const isMetabotEnabled = useMetabotEnabledEmbeddingAware({
    requireConfiguration: false,
  });
  if (!isAdmin || !isMetabotEnabled) {
    return null;
  }
  return (
    <Suspense fallback={null}>
      <LazyDoctorChat />
    </Suspense>
  );
}
