import {
  InteractiveDashboard,
  InteractiveQuestion,
  MetabaseProvider,
  defineMetabaseAuthConfig,
} from "@metabase/embedding-sdk-react";
import React from "react";

const authConfig = defineMetabaseAuthConfig({
  metabaseInstanceUrl: "https://your-metabase.example.com",
});

const ExampleDashboard = () => (
  // [<snippet example-dashboard>]
  <MetabaseProvider authConfig={authConfig}>
    <InteractiveDashboard dashboardId={1} withDownloads={true} />
  </MetabaseProvider>
  // [<endsnippet example-dashboard>]
);

const ExampleDownloadWidget = () => (
  // [<snippet example-download-widget>]
  <MetabaseProvider authConfig={authConfig}>
    <InteractiveQuestion questionId={1}>
      <InteractiveQuestion.Title />
      <InteractiveQuestion.QuestionVisualization />
      {/* Your own placement for the download button */}
      <InteractiveQuestion.DownloadWidgetDropdown />
    </InteractiveQuestion>
  </MetabaseProvider>
  // [<endsnippet example-download-widget>]
);

export { ExampleDashboard, ExampleDownloadWidget };