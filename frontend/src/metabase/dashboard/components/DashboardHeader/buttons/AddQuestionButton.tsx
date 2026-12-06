import { t } from "ttag";

import { ToolbarButton } from "metabase/common/components/ToolbarButton";
import { SIDEBAR_NAME } from "metabase/dashboard/constants";
import { useDashboardContext } from "metabase/dashboard/context/context";
import { useQuestionFromOptsBuilder } from "metabase/metadata-store";
import { useRegisterShortcut } from "metabase/palette/hooks/useRegisterShortcut";
import { useDispatch } from "metabase/redux";
import { Icon, Menu } from "metabase/ui";

import { addEmptyCard } from "../../CardQuerySidebar";
import { useIsCardBuilder } from "../../DashboardMode";
import { getNewQuestionUrl } from "../../QuestionPicker/actions";

export const AddQuestionButton = () => {
  const { toggleSidebar, sidebar, dashboard, onChangeLocation } =
    useDashboardContext();
  const buildQuestion = useQuestionFromOptsBuilder();

  const sidebarOpen = sidebar.name === SIDEBAR_NAME.addQuestion;
  const dispatch = useDispatch();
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

  // PROTOTYPE: in "Card builder", "+" offers a new card to build here, next to
  // adding an existing question
  if (isCardBuilder) {
    return (
      <Menu position="bottom-end">
        <Menu.Target>
          <ToolbarButton
            tooltipLabel={t`Add a card`}
            icon="add"
            isActive={sidebarOpen}
            aria-label={t`Add a card`}
          />
        </Menu.Target>
        <Menu.Dropdown>
          <Menu.Item
            leftSection={<Icon name="add" />}
            onClick={() => dispatch(addEmptyCard())}
          >
            {t`New card`}
          </Menu.Item>
          <Menu.Item
            leftSection={<Icon name="folder" />}
            onClick={() => toggleSidebar(SIDEBAR_NAME.addQuestion)}
          >
            {sidebarOpen ? t`Close the question list` : t`Existing question`}
          </Menu.Item>
        </Menu.Dropdown>
      </Menu>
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
