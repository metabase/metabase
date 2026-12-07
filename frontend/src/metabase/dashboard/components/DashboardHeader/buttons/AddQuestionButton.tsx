import { t } from "ttag";

import { ToolbarButton } from "metabase/common/components/ToolbarButton";
import { SIDEBAR_NAME } from "metabase/dashboard/constants";
import { useDashboardContext } from "metabase/dashboard/context/context";
import { useQuestionFromOptsBuilder } from "metabase/metadata-store";
import { useRegisterShortcut } from "metabase/palette/hooks/useRegisterShortcut";
import { PrototypeIcon } from "metabase/prototype";

import { useIsCardBuilder } from "../../DashboardMode";
import { getNewQuestionUrl } from "../../QuestionPicker/actions";

export const AddQuestionButton = () => {
  const { toggleSidebar, sidebar, dashboard, onChangeLocation } =
    useDashboardContext();
  const buildQuestion = useQuestionFromOptsBuilder();

  const sidebarOpen = sidebar.name === SIDEBAR_NAME.addQuestion;
  const isCardBuilder = useIsCardBuilder();

  const addQuestionButtonHint = sidebarOpen
    ? t`Close sidebar`
    : t`Add questions`;

  useRegisterShortcut([
    {
      id: "dashboard-add-notebook-question",
      perform: () =>
        onChangeLocation(
          getNewQuestionUrl({ dashboard, type: "notebook", buildQuestion }),
        ),
    },
    {
      id: "dashboard-add-native-question",
      perform: () =>
        onChangeLocation(
          getNewQuestionUrl({ dashboard, type: "native", buildQuestion }),
        ),
    },
    {
      id: "dashboard-toggle-add-question-sidepanel",
      perform: () => toggleSidebar(SIDEBAR_NAME.addQuestion),
    },
  ]);

  // PROTOTYPE: in "Card builder", "Add a card" only opens the side panel. The
  // card is made there: from a metric, a measure or a question, or as a new one.
  if (isCardBuilder) {
    return (
      <ToolbarButton
        tooltipLabel={sidebarOpen ? t`Close sidebar` : t`Add a card`}
        isActive={sidebarOpen}
        aria-label={t`Add a card`}
        onClick={() => toggleSidebar(SIDEBAR_NAME.addQuestion)}
      >
        <PrototypeIcon name="new_card" />
      </ToolbarButton>
    );
  }

  return (
    <ToolbarButton
      tooltipLabel={addQuestionButtonHint}
      icon="add"
      isActive={sidebar.name === SIDEBAR_NAME.addQuestion}
      onClick={() => toggleSidebar(SIDEBAR_NAME.addQuestion)}
      aria-label={addQuestionButtonHint}
    />
  );
};
