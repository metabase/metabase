import { qualityCheckList } from "metabase/data-studio/quality-checks/urls";
import * as Urls from "metabase/urls";

type TabName =
  | "guide"
  | "data"
  | "library"
  | "snippets"
  | "tests"
  | "actions"
  | "data-apps"
  | "transforms"
  | "quality-checks"
  | "dependencies"
  | "schema-viewer"
  | "glossary"
  | "git-sync"
  | "worktrees"
  | "settings";

export const getCurrentTab = (pathname: string): TabName => {
  switch (true) {
    case pathname.startsWith(Urls.dataStudioGuide()):
      return "guide";
    case pathname.startsWith(Urls.dataStudioGlossary()):
      return "glossary";
    case pathname.startsWith(Urls.dataStudioGitSync()):
      return "git-sync";
    case pathname.startsWith(Urls.dataStudioWorktrees()):
      return "worktrees";
    case pathname.startsWith(Urls.dependencyGraph()):
      return "dependencies";
    case pathname.startsWith(Urls.dataStudioSchemaViewer()):
      return "schema-viewer";
    case pathname.startsWith(Urls.dataStudioSnippets()):
      return "snippets";
    case pathname.startsWith(Urls.dataStudioTestFixtures()):
    case pathname.startsWith(Urls.dataStudioTestSuites()):
      return "tests";
    case pathname.startsWith(Urls.dataStudioActions()):
      return "actions";
    case pathname.startsWith(Urls.dataStudioDataApps()):
      return "data-apps";
    case pathname.startsWith(Urls.dataStudioLibrary()):
      return "library";
    case pathname.startsWith(Urls.transformList()):
      return "transforms";
    case pathname.startsWith(qualityCheckList()):
      return "quality-checks";
    case pathname.startsWith(Urls.dataStudioData()):
      return "data";
    case pathname.startsWith(Urls.dataStudioSettings()):
      return "settings";
    default:
      return "guide";
  }
};
