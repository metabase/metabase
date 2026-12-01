import { usePageTitle } from "metabase/hooks/use-page-title";

import { SimpleGuideLayout } from "./guide/SimpleGuideLayout";

/** PROTOTYPE: the `/data-apps` page in the main app. It walks through the steps to a first data app. */
export function DataAppsGuidePage() {
  usePageTitle("Data apps");

  return <SimpleGuideLayout />;
}
