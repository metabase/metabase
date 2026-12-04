import { t } from "ttag";

import { usePageTitle } from "metabase/hooks/use-page-title";

export function NewHttpActionFromTemplatePage() {
  usePageTitle(t`New HTTP action`);

  return <div data-testid="new-http-action-from-template-page" />;
}
