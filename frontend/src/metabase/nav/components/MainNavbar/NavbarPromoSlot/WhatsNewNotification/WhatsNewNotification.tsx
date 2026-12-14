import { t } from "ttag";

import { NavbarPromoCard } from "../../../NavbarPromoCard";

import { useWhatsNewNotification } from "./hooks";
import Sparkles from "./sparkles.svg?component";

export function WhatsNewNotification() {
  const { releaseNotesUrl, handleDismiss } = useWhatsNewNotification();
  if (!releaseNotesUrl) {
    return null;
  }

  return (
    <NavbarPromoCard
      icon={<Sparkles />}
      // eslint-disable-next-line metabase/no-literal-metabase-strings -- This only shows for admins
      title={t`Metabase has been updated`}
      linkText={t`See what's new`}
      linkHref={releaseNotesUrl}
      external
      onDismiss={handleDismiss}
    />
  );
}
