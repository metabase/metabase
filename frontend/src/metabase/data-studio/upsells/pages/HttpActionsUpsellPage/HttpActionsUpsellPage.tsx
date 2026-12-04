import { t } from "ttag";

import { usePageTitle } from "metabase/hooks/use-page-title";

import { BaseUpsellPage } from "../../components/BaseUpsellPage";

export function HttpActionsUpsellPage() {
  usePageTitle(t`HTTP actions`);

  return (
    <BaseUpsellPage
      campaign="data-studio-http-actions"
      location="data-studio-http-actions-page"
      header={t`HTTP actions`}
      title={t`Call your APIs from data apps`}
      description={t`Define actions that send HTTP requests to your own services and to third-party APIs, start from templates for common tools, and manage the secrets and variables they use. Your data apps can then run them.`}
    />
  );
}
