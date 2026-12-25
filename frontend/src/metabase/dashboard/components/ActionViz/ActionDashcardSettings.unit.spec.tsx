import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupActionsEndpoints,
  setupCardsEndpoints,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import {
  createMockDashboardState,
  createMockState,
  createMockStoreDashboard,
} from "__support__/state";
import {
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { useSelector } from "metabase/redux";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  ActionDashboardCard,
  WritebackParameter,
} from "metabase-types/api";
import {
  createMockActionDashboardCard,
  createMockActionParameter,
  createMockCard,
  createMockCollection,
  createMockCollectionItem,
  createMockDashboard,
  createMockDashboardCard,
  createMockDatabase,
  createMockFieldSettings,
  createMockImplicitCUDActions,
  createMockParameter,
  createMockQueryAction,
  createMockUser,
} from "metabase-types/api/mocks";

import { ActionDashcardSettings } from "./ActionDashcardSettings";

const dashboardParameter = createMockParameter({
  id: "dash-param-id",
  name: "Dashboard Parameter",
  slug: "dashboard-parameter",
});

const actionParameter1 = createActionParameter(1);
const actionParameter2 = createActionParameter(2);
const actionParameterRequired = createActionParameter(3, { required: true });

const models = [
  createMockCard({ id: 1, name: "Model Uno", type: "model" }),
  createMockCard({ id: 2, name: "Model Deux", type: "model" }),
];

const actions1 = [
  createMockQueryAction({ id: 1, name: "Action Uno", model_id: models[0].id }),
  createMockQueryAction({ id: 2, name: "Action Dos", model_id: models[0].id }),
  createMockQueryAction({ id: 3, name: "Action Tres", model_id: models[0].id }),
];

const actions2 = [
  createMockQueryAction({ id: 11, name: "Action Un", model_id: models[1].id }),
  createMockQueryAction({
    id: 12,
    name: "Action Deux",
    model_id: models[1].id,
  }),
  createMockQueryAction({
    id: 13,
    name: "Action Trois",
    model_id: models[1].id,
    parameters: [actionParameter1, actionParameter2],
  }),
];

const implicitActions = createMockImplicitCUDActions(models[1].id, 123);

const dataActionCollection = createMockCollection({
  id: 50,
  name: "Data Action Folder",
  namespace: "data-actions",
});

const dataActions = [
  createMockQueryAction({
    id: 21,
    name: "Data Action Root",
    model_id: null,
    parameters: [createActionParameter(4)],
  }),
  createMockQueryAction({
    id: 22,
    name: "Data Action In Folder",
    model_id: null,
    collection_id: dataActionCollection.id,
  }),
  createMockQueryAction({
    id: 23,
    name: "Data App Action",
    model_id: null,
    collection_id: 60,
  }),
];

const dashcard = createMockDashboardCard();
const actionDashcard = createMockActionDashboardCard({ id: 2 });
const actionDashcardWithAction = createMockActionDashboardCard({
  id: 3,
  action: actions2[2],
});

const dashboard = createMockDashboard({
  dashcards: [dashcard, actionDashcard, actionDashcardWithAction],
  parameters: [dashboardParameter],
});

const DEFAULT_VALUE = "default value";

type SetupOpts = Partial<
  React.ComponentProps<typeof ActionDashcardSettings>
> & {
  isAdmin?: boolean;
  canWriteActions?: boolean;
  hasActions?: boolean;
};

const setup = ({
  isAdmin = true,
  canWriteActions = true,
  hasActions = true,
  ...options
}: SetupOpts = {}) => {
  const searchItems = hasActions
    ? models.map((model) =>
        createMockCollectionItem({ ...model, model: "dataset" }),
      )
    : [];
  const actions = hasActions
    ? [...actions1, ...actions2, ...implicitActions, ...dataActions]
    : [];
  const closeSpy = jest.fn();

  setupSearchEndpoints(searchItems);
  setupCardsEndpoints(models);
  setupCollectionsEndpoints({ collections: [dataActionCollection] });
  setupActionsEndpoints(
    actions.map((action) => ({ ...action, can_write: canWriteActions })),
  );

  renderWithProviders(
    <ActionDashcardSettings
      onClose={closeSpy}
      dashboard={dashboard}
      dashcard={actionDashcard}
      {...options}
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
    },
  );

  return { closeSpy };
};

describe("ActionViz > ActionDashcardSettings", () => {
  it("links admins to the data actions page when there are no actions", async () => {
    setup({ hasActions: false });

    expect(await screen.findByText("No actions found")).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Create new action" }),
    ).toHaveAttribute("href", Urls.dataStudioActions());
  });

  it("offers non-admins no link when there are no actions", async () => {
    setup({ hasActions: false, isAdmin: false });

    expect(await screen.findByText("No actions found")).toBeInTheDocument();
    expect(screen.queryByText("Create new action")).not.toBeInTheDocument();
  });

  describe.each([
    { required: true, mapped: true, hasDefaultValue: true },
    { required: true, mapped: true, hasDefaultValue: false },
    { required: true, mapped: false, hasDefaultValue: true },
    { required: true, mapped: false, hasDefaultValue: false },
    { required: false, mapped: true, hasDefaultValue: true },
    { required: false, mapped: true, hasDefaultValue: false },
    { required: false, mapped: false, hasDefaultValue: true },
    { required: false, mapped: false, hasDefaultValue: false },
  ])(
    "when not hidden, required: $required, mapped: $mapped, hasDefaultValue: $hasDefaultValue",
    ({ required, mapped, hasDefaultValue }) => {
      beforeEach(() => {
        const getDashcard = dashcardFactory({
          required,
          mapped,
          hasDefaultValue,
          hidden: false,
        });

        setup({
          dashcard: getDashcard(),
        });
      });

      it("doesn't show a hidden badge for not hidden field", () => {
        const formSection = screen.getByTestId(
          `parameter-form-section-${actionParameter1.id}`,
        );

        expect(
          within(formSection).queryByText("Hidden"),
        ).not.toBeInTheDocument();
      });

      it("doesn't show validation error", () => {
        const formSection = screen.getByTestId(
          `parameter-form-section-${actionParameter1.id}`,
        );

        expect(
          within(formSection).queryByText(`${actionParameter1.name}: required`),
        ).not.toBeInTheDocument();
      });

      it("allows to submit a form", () => {
        expect(screen.getByRole("button", { name: "Done" })).toBeEnabled();
      });

      it("populates popover properly", async () => {
        const formSection = screen.getByTestId(
          `parameter-form-section-${actionParameter1.id}`,
        );

        await userEvent.click(
          within(formSection).getByTestId("parameter-mapping-select"),
        );

        const popover = await screen.findByRole("listbox");

        expect(
          within(popover).getByText(dashboardParameter.name),
        ).toBeInTheDocument();
        expect(within(popover).getByText("Ask the user")).toBeInTheDocument();
      });
    },
  );

  describe.each([
    { required: true, mapped: true, hasDefaultValue: true },
    { required: true, mapped: true, hasDefaultValue: false },
    { required: true, mapped: false, hasDefaultValue: true },
    { required: true, mapped: false, hasDefaultValue: false },
    { required: false, mapped: true, hasDefaultValue: true },
    { required: false, mapped: true, hasDefaultValue: false },
    { required: false, mapped: false, hasDefaultValue: true },
    { required: false, mapped: false, hasDefaultValue: false },
  ])(
    "when hidden, required: $required, mapped: $mapped, hasDefaultValue: $hasDefaultValue",
    ({ required, mapped, hasDefaultValue }) => {
      beforeEach(() => {
        const getDashcard = dashcardFactory({
          required,
          mapped,
          hasDefaultValue,
          hidden: true,
        });

        setup({
          dashcard: getDashcard(),
        });
      });

      it("shows a hidden badge", () => {
        const formSection = screen.getByTestId(
          `parameter-form-section-${actionParameter1.id}`,
        );

        expect(within(formSection).getByText("Hidden")).toBeInTheDocument();
      });

      it("populates popover properly", async () => {
        const formSection = screen.getByTestId(
          `parameter-form-section-${actionParameter1.id}`,
        );

        await userEvent.click(
          within(formSection).getByTestId("parameter-mapping-select"),
        );

        const popover = await screen.findByRole("listbox");

        expect(
          within(popover).queryByText("Ask the user"),
        ).not.toBeInTheDocument();
      });
    },
  );

  describe("when hidden, required, but not mapped and no default value", () => {
    beforeEach(() => {
      const getDashcard = dashcardFactory({
        required: true,
        mapped: false,
        hasDefaultValue: false,
        hidden: true,
      });

      setup({
        dashcard: getDashcard(),
      });
    });

    it("doesn't allow to submit a form", () => {
      expect(screen.getByRole("button", { name: "Done" })).toBeDisabled();
    });

    it("shows validation error for not required field", () => {
      const formSection = screen.getByTestId(
        `parameter-form-section-${actionParameter1.id}`,
      );

      expect(
        within(formSection).getByText(`${actionParameter1.name}: required`),
      ).toBeInTheDocument();
    });
  });

  describe("when hidden, required, has default value, but not mapped", () => {
    beforeEach(() => {
      const getDashcard = dashcardFactory({
        required: true,
        mapped: false,
        hasDefaultValue: true,
        hidden: true,
      });

      setup({
        dashcard: getDashcard(),
      });
    });

    it("populates popover properly", async () => {
      const formSection = screen.getByTestId(
        `parameter-form-section-${actionParameter1.id}`,
      );

      await userEvent.click(
        within(formSection).getByTestId("parameter-mapping-select"),
      );

      const popover = await screen.findByRole("listbox");

      expect(within(popover).getByText("Select a value")).toBeInTheDocument();
      expect(within(popover).getByText(DEFAULT_VALUE)).toBeInTheDocument();
      expect(
        within(popover).queryByText("Ask the user"),
      ).not.toBeInTheDocument();
      expect(
        within(popover).getByText(dashboardParameter.name),
      ).toBeInTheDocument();
    });
  });

  describe.each([
    { required: true, mapped: true },
    { required: true, mapped: false },
    { required: false, mapped: true },
    { required: false, mapped: false },
  ])(
    "when hidden and has default value, required: $required, mapped: $mapped",
    ({ required, mapped }) => {
      beforeEach(() => {
        const getDashcard = dashcardFactory({
          required,
          mapped,
          hasDefaultValue: true,
          hidden: true,
        });

        setup({
          dashcard: getDashcard(),
        });
      });

      it("populates popover properly", async () => {
        const formSection = screen.getByTestId(
          `parameter-form-section-${actionParameter1.id}`,
        );

        await userEvent.click(
          within(formSection).getByTestId("parameter-mapping-select"),
        );

        const popover = await screen.findByRole("listbox");

        expect(
          within(popover).queryByText("Ask the user"),
        ).not.toBeInTheDocument();
      });

      it("allows to submit a form", () => {
        expect(screen.getByRole("button", { name: "Done" })).toBeEnabled();
      });
    },
  );

  describe.each([{ required: true }, { required: false }])(
    "when hidden, mapped but no default value, required: $required",
    ({ required }) => {
      beforeEach(() => {
        const getDashcard = dashcardFactory({
          required,
          mapped: true,
          hasDefaultValue: false,
          hidden: true,
        });

        setup({
          dashcard: getDashcard(),
        });
      });

      it("populates popover properly", async () => {
        const formSection = screen.getByTestId(
          `parameter-form-section-${actionParameter1.id}`,
        );

        await userEvent.click(
          within(formSection).getByTestId("parameter-mapping-select"),
        );

        const popover = await screen.findByRole("listbox");

        expect(within(popover).getByText("Select a value")).toBeInTheDocument();
        expect(
          within(popover).queryByText("Ask the user"),
        ).not.toBeInTheDocument();
      });
    },
  );

  describe("when there are required, hidden, but not mapped parameters and no default value", () => {
    const action = createMockQueryAction({
      ...actions1[0],
      parameters: [actionParameter1, actionParameterRequired],
      visualization_settings: {
        fields: {
          [actionParameter1.id]: createMockFieldSettings({
            id: actionParameter1.id,
            hidden: false,
          }),
          [actionParameterRequired.id]: createMockFieldSettings({
            id: actionParameterRequired.id,
            hidden: true,
          }),
        },
      },
    });

    const dashcard = {
      ...actionDashcardWithAction,
      action: action,
    };

    beforeEach(() => {
      setup({
        dashcard: dashcard,
      });
    });

    it("shows validation error for not required field", () => {
      const formSection = screen.getByTestId(
        `parameter-form-section-${actionParameterRequired.id}`,
      );

      expect(
        within(formSection).getByText(
          `${actionParameterRequired.name}: required`,
        ),
      ).toBeInTheDocument();
    });

    it("doesn't allow to submit a form", () => {
      expect(screen.getByRole("button", { name: "Done" })).toBeDisabled();
    });

    it("shows a placeholder text to select a value", () => {
      const formSection = screen.getByTestId(
        `parameter-form-section-${actionParameterRequired.id}`,
      );

      expect(
        within(formSection).getByTestId("parameter-mapping-select"),
      ).toHaveValue("Select a value");
    });
  });

  it("shows the action dashcard settings component", () => {
    setup();

    expect(screen.getByText("Action Library")).toBeInTheDocument();
    expect(screen.getByText(/Select an action/i)).toBeInTheDocument();
  });

  it("loads the model list", async () => {
    setup();

    expect(screen.getByText("Action Library")).toBeInTheDocument();
    await screen.findByText("Model Uno");
    await screen.findByText("Model Deux");
  });

  it("shows actions within their respective models", async () => {
    setup();

    const modelExpander = await screen.findByText("Model Uno");

    expect(screen.queryByText("Action Uno")).not.toBeInTheDocument();

    await userEvent.click(modelExpander);

    await screen.findByText("Action Uno");
    expect(screen.getByText("Action Uno")).toBeInTheDocument();
    expect(screen.getByText("Action Dos")).toBeInTheDocument();
  });

  it("lists the data actions in their own section", async () => {
    setup();

    expect(await screen.findByText("Data actions")).toBeInTheDocument();
    expect(screen.getByText("Data Action Root")).toBeInTheDocument();
    expect(screen.getByText("Data Action In Folder")).toBeInTheDocument();
    expect(screen.queryByText("Data App Action")).not.toBeInTheDocument();
  });

  it("shows the data action assigned to a dashcard as selected", async () => {
    setup({
      dashcard: createMockActionDashboardCard({
        id: 4,
        action: dataActions[0],
      }),
    });

    expect(
      await screen.findByTestId("action-item-Data Action Root"),
    ).toHaveAttribute("aria-selected", "true");
    expect(
      screen.getByText(/the values for 'Data Action Root'/i),
    ).toBeInTheDocument();
  });

  it("shows the action assigned to a dashcard", async () => {
    setup({
      dashcard: actionDashcardWithAction,
    });

    // action name should be visible in library and parameter mapper
    expect(await screen.findByText("Action Trois")).toBeInTheDocument();
    expect(
      await screen.findByText(/the values for 'Action Trois'/i),
    ).toBeInTheDocument();
  });

  it("should be valid and not crash when the action does not have parameters (metabase#32665)", async () => {
    const { closeSpy } = setup({
      dashcard: createMockActionDashboardCard({
        action: createMockQueryAction(),
      }),
    });
    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    expect(closeSpy).toHaveBeenCalled();
  });

  it("shows parameters for an action", async () => {
    setup({
      dashcard: actionDashcardWithAction,
    });
    expect(screen.getByText("Action Parameter 1")).toBeInTheDocument();
    expect(screen.getByText("Action Parameter 2")).toBeInTheDocument();
  });

  it("supports inline edit for implit and query actions", async () => {
    setup({
      dashcard: actionDashcardWithAction,
    });

    await waitForLoaderToBeRemoved();
    await waitFor(() => {
      expect(
        screen.getByTestId(`action-item-${actions2[0].name}`),
      ).toBeInTheDocument();
    });

    const queryAction = screen.getByTestId(`action-item-${actions2[0].name}`);
    const implicitAction = screen.getByTestId(
      `action-item-${implicitActions[0].name}`,
    );

    expect(queryAction).toBeInTheDocument();
    expect(implicitAction).toBeInTheDocument();

    expect(
      within(queryAction).getByRole("button", { name: "pencil icon" }),
    ).toBeInTheDocument();
    expect(
      within(implicitAction).getByRole("button", { name: "pencil icon" }),
    ).toBeInTheDocument();
  });

  it("doesn't offer creating or editing actions to non-admins", async () => {
    setup({
      dashcard: actionDashcardWithAction,
      isAdmin: false,
      canWriteActions: false,
    });

    await waitForLoaderToBeRemoved();
    const queryAction = await screen.findByTestId(
      `action-item-${actions2[0].name}`,
    );

    expect(
      within(queryAction).queryByRole("button", { name: "pencil icon" }),
    ).not.toBeInTheDocument();
    expect(screen.queryByText("Create new action")).not.toBeInTheDocument();
  });

  it("can close the modal with the done button", async () => {
    const { closeSpy } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    expect(closeSpy).toHaveBeenCalledTimes(1);
  });
});

function createActionParameter(
  id: number,
  options: Partial<WritebackParameter> = {},
) {
  return createMockActionParameter({
    id: `action-param-id-${id}`,
    name: `Action Parameter ${id}`,
    slug: `action-parameter-${id}`,
    target: ["variable", ["template-tag", `action-parameter-${id}`]],
    ...options,
  });
}

function dashcardFactory({
  required,
  hidden,
  mapped,
  hasDefaultValue,
}: {
  required: boolean;
  hidden: boolean;
  mapped: boolean;
  hasDefaultValue?: boolean;
}) {
  const action = {
    ...actions1[0],
    parameters: [actionParameter1],
    visualization_settings: {
      fields: {
        [actionParameter1.id]: createMockFieldSettings({
          id: actionParameter1.id,
          hidden,
          required,
          defaultValue: hasDefaultValue ? DEFAULT_VALUE : undefined,
        }),
      },
    },
  };

  const dashcard = {
    ...actionDashcardWithAction,
    action: action,
    parameter_mappings: mapped
      ? action.parameters.map((parameter) => ({
          parameter_id: dashboardParameter.id,
          target: parameter.target,
        }))
      : [],
  };

  return () => dashcard;
}

describe("ActionViz > ActionDashcardSettings > inline action edit", () => {
  const newScoreParameter = createMockActionParameter({
    id: "new-score",
    name: "New Score",
    slug: "new_score",
    type: "number/=",
    target: ["variable", ["template-tag", "new_score"]],
  });
  const updateScoreAction = createMockQueryAction({
    id: 21,
    name: "Update Score",
    model_id: models[1].id,
    database_id: 1,
    can_write: true,
    dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "UPDATE scores SET score = {{new_score}}",
    }),
    parameters: [newScoreParameter],
    visualization_settings: {
      fields: {
        [newScoreParameter.id]: createMockFieldSettings({
          id: newScoreParameter.id,
          fieldType: "number",
          inputType: "number",
          required: true,
          hidden: false,
        }),
      },
    },
  });
  const dashcardWithUpdateScore = createMockActionDashboardCard({
    id: 5,
    action: updateScoreAction,
    parameter_mappings: [],
  });

  function StoreActionDashcardSettings() {
    // The store only holds the action dashcard this test put there
    const storeDashcard = useSelector(
      (state) => state.dashboard.dashcards[dashcardWithUpdateScore.id],
    ) as ActionDashboardCard;
    return (
      <ActionDashcardSettings
        dashboard={dashboard}
        dashcard={storeDashcard}
        onClose={jest.fn()}
      />
    );
  }

  function setupInlineEdit() {
    setupSearchEndpoints(
      models.map((model) =>
        createMockCollectionItem({ ...model, model: "dataset" }),
      ),
    );
    setupCardsEndpoints(models);
    setupCollectionsEndpoints({ collections: [] });
    setupDatabasesEndpoints([
      createMockDatabase({ settings: { "database-enable-actions": true } }),
    ]);
    setupActionsEndpoints([updateScoreAction]);
    // Echo the edited action back, like the API does
    fetchMock.modifyRoute(`action-${updateScoreAction.id}-put`, {
      response: (call: { options: RequestInit }) => {
        const edits: unknown = JSON.parse(String(call.options.body));
        return typeof edits === "object"
          ? { ...updateScoreAction, ...edits }
          : updateScoreAction;
      },
    });

    renderWithProviders(<StoreActionDashcardSettings />, {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
        dashboard: createMockDashboardState({
          dashboardId: dashboard.id,
          dashboards: {
            [dashboard.id]: createMockStoreDashboard({
              id: dashboard.id,
              dashcards: [dashcardWithUpdateScore.id],
            }),
          },
          dashcards: { [dashcardWithUpdateScore.id]: dashcardWithUpdateScore },
        }),
      }),
    });
  }

  it("shows the updated action on the mapping form after hiding a required field", async () => {
    setupInlineEdit();

    const actionItem = await screen.findByTestId(
      `action-item-${updateScoreAction.name}`,
    );
    expect(screen.queryByText("New Score: required")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Done" })).toBeEnabled();

    await userEvent.click(
      within(actionItem).getByRole("button", { name: "pencil icon" }),
    );
    const actionCreator = await screen.findByTestId("action-creator");
    await userEvent.click(
      await within(actionCreator).findByRole("checkbox", {
        name: "Show field",
      }),
    );
    await userEvent.click(
      within(actionCreator).getByRole("button", { name: "Update" }),
    );

    await waitFor(() => {
      expect(screen.queryByTestId("action-creator")).not.toBeInTheDocument();
    });
    expect(screen.getByText("New Score: required")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Done" })).toBeDisabled();
  });
});
