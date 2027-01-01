import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import { setupSubscriptionsEndpoint } from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { MockDashboardContext } from "metabase/dashboard/context/mock-context";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { createMockUiParameter } from "metabase-lib/v1/parameters/mock";
import type { UiParameter } from "metabase-lib/v1/parameters/types";
import type {
  DashboardCard,
  DashboardParameterMapping,
  DashboardSubscription,
} from "metabase-types/api";
import {
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardSubscription,
  createMockParameter,
} from "metabase-types/api/mocks";
import { ORDERS, createSampleDatabase } from "metabase-types/api/mocks/presets";

import { ParameterSidebar } from "./ParameterSidebar";

const ORDERS_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
);

interface SetupOpts {
  initialParameter: UiParameter;
  nextParameter?: UiParameter;
  otherParameters: UiParameter[];
  hasMapping?: boolean;
  subscriptions?: DashboardSubscription[];
  subscriptionsDelay?: number;
  removeParameter?: (parameterId: string) => Promise<any>;
}

const setup = ({
  initialParameter,
  nextParameter,
  otherParameters,
  hasMapping,
  subscriptions = [],
  subscriptionsDelay,
  removeParameter,
}: SetupOpts): {
  clickNextParameterButton: () => Promise<void>;
} => {
  setupSubscriptionsEndpoint(subscriptions, { delay: subscriptionsDelay });

  const NEXT_PARAMETER_BUTTON_ID = "parameter-sidebar-test-change";

  const TestWrapper = ({
    initialParameter,
    nextParameter,
    otherParameters,
    hasMapping = false,
  }: SetupOpts) => {
    const [parameter, setParameter] = useState(initialParameter);

    return (
      <div>
        <button
          data-testid={NEXT_PARAMETER_BUTTON_ID}
          onClick={() => nextParameter && setParameter(nextParameter)}
        >
          Next Parameter Button
        </button>
        <MockDashboardContext
          dashboard={createMockDashboard({
            dashcards: hasMapping
              ? [
                  createMockDashboardCard({
                    parameter_mappings: [
                      {
                        card_id: 1,
                        parameter_id: parameter.id,
                        target: ["variable", ["template-tag", "id"]],
                      },
                    ],
                  }),
                ]
              : [],
          })}
          parameters={[parameter, ...otherParameters]}
          editingParameter={parameter}
          removeParameter={removeParameter}
        >
          <ParameterSidebar />
        </MockDashboardContext>
      </div>
    );
  };

  renderWithProviders(
    <TestWrapper
      initialParameter={initialParameter}
      nextParameter={nextParameter}
      otherParameters={otherParameters}
      hasMapping={hasMapping}
    />,
  );

  return {
    clickNextParameterButton: () =>
      userEvent.click(screen.getByTestId(NEXT_PARAMETER_BUTTON_ID)),
  };
};

async function fillValue(input: HTMLElement, value: string) {
  await userEvent.clear(input);
  await userEvent.type(input, value);
}

async function clickRemove() {
  const button = await screen.findByRole("button", { name: "Remove" });
  await waitFor(() => expect(button).toBeEnabled());
  await userEvent.click(button);
}

describe("ParameterSidebar", () => {
  describe("filter coverage", () => {
    const parameter = createMockUiParameter({
      id: "period",
      type: "date/all-options",
      sectionId: "date",
    });
    const mapping: Omit<DashboardParameterMapping, "card_id"> = {
      parameter_id: parameter.id,
      target: ["dimension", ["field", ORDERS.CREATED_AT, null]],
    };
    const ordersCard = (id: number) =>
      createMockCard({ id, dataset_query: ORDERS_QUERY });
    // A native query without template tags has no fields a filter can map to,
    // so the mapping UI shows "No valid fields" for it.
    const unmappableCard = (id: number) =>
      createMockCard({
        id,
        dataset_query: Lib.toJsQuery(
          Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query: "SELECT 1" }),
        ),
      });

    const renderCoverage = (
      dashcards: DashboardCard[],
      selectedTabId: number | null,
    ) => {
      setupSubscriptionsEndpoint([]);
      renderWithProviders(
        <MockDashboardContext
          dashboard={createMockDashboard({ dashcards })}
          selectedTabId={selectedTabId}
          parameters={[parameter]}
          editingParameter={parameter}
        >
          <ParameterSidebar />
        </MockDashboardContext>,
        {
          storeInitialState: createMockState({
            entities: createMockEntitiesState({
              databases: [createSampleDatabase()],
            }),
          }),
        },
      );
    };

    it("counts fully connected question cards on the selected tab", () => {
      renderCoverage(
        [
          createMockDashboardCard({
            id: 1,
            dashboard_tab_id: 10,
            card_id: 1,
            card: ordersCard(1),
            parameter_mappings: [{ ...mapping, card_id: 1 }],
          }),
          createMockDashboardCard({
            id: 2,
            dashboard_tab_id: 10,
            card_id: 2,
            card: ordersCard(2),
            series: [ordersCard(3)],
            parameter_mappings: [{ ...mapping, card_id: 2 }],
          }),
          createMockDashboardCard({
            id: 4,
            dashboard_tab_id: 20,
            card_id: 4,
            card: ordersCard(4),
            parameter_mappings: [{ ...mapping, card_id: 4 }],
          }),
        ],
        10,
      );

      expect(
        screen.getByText("1 of 2 question cards fully connected"),
      ).toBeInTheDocument();
    });

    it("leaves out cards that have no field the filter can map to", () => {
      renderCoverage(
        [
          createMockDashboardCard({
            id: 1,
            dashboard_tab_id: 10,
            card_id: 1,
            card: ordersCard(1),
            parameter_mappings: [{ ...mapping, card_id: 1 }],
          }),
          createMockDashboardCard({
            id: 2,
            dashboard_tab_id: 10,
            card_id: 2,
            card: unmappableCard(2),
          }),
          createMockDashboardCard({
            id: 3,
            dashboard_tab_id: 10,
            card_id: 3,
            card: ordersCard(3),
            series: [unmappableCard(4)],
            parameter_mappings: [{ ...mapping, card_id: 3 }],
          }),
        ],
        10,
      );

      expect(
        screen.getByText("2 of 2 question cards fully connected"),
      ).toBeInTheDocument();
    });

    it("counts every question card on a dashboard without tabs", () => {
      renderCoverage(
        [
          createMockDashboardCard({
            id: 1,
            dashboard_tab_id: undefined,
            card_id: 1,
            card: ordersCard(1),
            parameter_mappings: [{ ...mapping, card_id: 1 }],
          }),
          createMockDashboardCard({
            id: 2,
            dashboard_tab_id: undefined,
            card_id: 2,
            card: ordersCard(2),
          }),
        ],
        null,
      );

      expect(
        screen.getByText("1 of 2 question cards fully connected"),
      ).toBeInTheDocument();
    });

    it("hides the count when no card can be mapped to the filter", () => {
      renderCoverage(
        [
          createMockDashboardCard({
            id: 1,
            card_id: 1,
            card: unmappableCard(1),
          }),
        ],
        null,
      );

      expect(screen.queryByText(/fully connected/)).not.toBeInTheDocument();
    });
  });

  it("should not update the label if the slug is duplicated with another parameter", async () => {
    setup({
      initialParameter: createMockUiParameter({
        id: "id2",
        name: "Foo",
        slug: "foo",
        sectionId: "string",
      }),
      otherParameters: [
        createMockUiParameter({
          id: "id1",
          name: "Baz",
          slug: "baz",
          sectionId: "string",
        }),
      ],
    });

    await userEvent.click(screen.getByRole("tab", { name: "Filter settings" }));
    const labelInput = screen.getByLabelText("Label");
    await fillValue(labelInput, "Baz");
    // expect there to be an error message with the text "This label is already in use"
    const error = /this label is already in use/i;
    expect(screen.getByText(error)).toBeInTheDocument();
    act(() => {
      labelInput.blur();
    });
    // when the input blurs, the value should have reverted to the original
    expect(labelInput).toHaveValue("Foo");
    // the error message should disappear
    expect(screen.queryByText(error)).not.toBeInTheDocument();

    // sanity check with another value
    await fillValue(labelInput, "Bar");
    act(() => {
      labelInput.blur();
    });
    expect(labelInput).toHaveValue("Bar");

    // `MoveParameterMenu` loads the dashboard's tabs, which lands after these
    // assertions with nothing visible to wait on.
    await waitForRequestsToSettle();
  });

  it("if the parameter updates, the label should update (metabase#34611)", async () => {
    const initialParameter = createMockUiParameter({
      id: "id1",
      name: "Foo",
      slug: "foo",
      sectionId: "string",
    });
    const nextParameter = createMockUiParameter({
      id: "id1",
      name: "Bar",
      slug: "Bar",
      sectionId: "string",
    });
    const { clickNextParameterButton } = setup({
      initialParameter,
      nextParameter,
      otherParameters: [],
    });

    const labelInput = screen.getByLabelText("Label");
    expect(labelInput).toHaveValue("Foo");
    await clickNextParameterButton();
    expect(labelInput).toHaveValue("Bar");
  });

  describe("when parameter can't use link filters", () => {
    it("resets tab to 'Filter settings' on parameter change", async () => {
      const initialParameter = createMockUiParameter({
        id: "id1",
        name: "Foo",
        slug: "foo",
        sectionId: "string",
      });
      const nextParameter = createMockUiParameter({
        id: "id2",
        name: "Bar",
        slug: "Bar",
        type: "date/single",
        sectionId: "date",
      });

      const { clickNextParameterButton } = setup({
        initialParameter,
        nextParameter,
        otherParameters: [],
      });

      // switch tab
      await userEvent.click(
        screen.getByRole("tab", { name: "Linked filters" }),
      );

      await clickNextParameterButton();

      // verify tabs are not rendered if there's only 1 tab
      expect(
        screen.queryByRole("tab", { name: "Linked filters" }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("tab", { name: "Filter settings" }),
      ).not.toBeInTheDocument();

      // verify tab content corresponds to Filter settings
      expect(
        screen.queryByText("Limit this filter's choices"),
      ).not.toBeInTheDocument();
      expect(
        screen.getByRole("textbox", {
          name: "Label",
        }),
      ).toHaveValue("Bar");
    });
  });

  describe("removing a parameter that affects active subscriptions (metabase#54603)", () => {
    const filterParameter = createMockUiParameter({
      id: "filter-id",
      name: "Category",
      slug: "category",
      sectionId: "string",
    });

    it("removes the parameter immediately when no active subscriptions reference it", async () => {
      const removeParameter = jest.fn();
      setup({
        initialParameter: filterParameter,
        otherParameters: [],
        subscriptions: [],
        removeParameter,
      });

      await clickRemove();
      expect(removeParameter).toHaveBeenCalledWith("filter-id");
      expect(
        screen.queryByRole("dialog", { name: /remove this filter/i }),
      ).not.toBeInTheDocument();
    });

    it("warns before removing a parameter that is used by an active subscription", async () => {
      const removeParameter = jest.fn();
      const subscription = createMockDashboardSubscription({
        id: 42,
        name: "Weekly email",
        dashboard_id: 1,
        parameters: [createMockParameter({ id: "filter-id" })],
      });

      setup({
        initialParameter: filterParameter,
        otherParameters: [],
        subscriptions: [subscription],
        removeParameter,
      });

      await clickRemove();

      // The remove is not called yet — a confirmation modal appears first
      expect(removeParameter).not.toHaveBeenCalled();
      const dialog = await screen.findByRole("dialog");
      expect(dialog).toHaveTextContent(/active subscription/i);
      expect(dialog).toHaveTextContent(/archive/i);
    });

    it("removes the parameter immediately when active subscriptions only reference another parameter", async () => {
      const removeParameter = jest.fn();
      const vendorParameter = createMockUiParameter({
        id: "vendor-id",
        name: "Vendor",
        slug: "vendor",
        sectionId: "string",
      });
      const subscription = createMockDashboardSubscription({
        id: 42,
        dashboard_id: 1,
        parameters: [createMockParameter({ id: "filter-id" })],
      });

      setup({
        initialParameter: vendorParameter,
        otherParameters: [filterParameter],
        subscriptions: [subscription],
        removeParameter,
      });

      await clickRemove();
      expect(removeParameter).toHaveBeenCalledTimes(1);
      expect(removeParameter).toHaveBeenCalledWith("vendor-id");
      expect(
        screen.queryByRole("dialog", { name: /remove this filter/i }),
      ).not.toBeInTheDocument();
    });

    it("keeps 'Remove' disabled until the dashboard's active subscriptions load, then warns", async () => {
      const removeParameter = jest.fn();
      const subscription = createMockDashboardSubscription({
        id: 42,
        dashboard_id: 1,
        parameters: [createMockParameter({ id: "filter-id" })],
      });

      setup({
        initialParameter: filterParameter,
        otherParameters: [],
        subscriptions: [subscription],
        subscriptionsDelay: 200,
        removeParameter,
      });

      const button = await screen.findByRole("button", { name: "Remove" });
      expect(button).toBeDisabled();
      await waitFor(() => expect(button).toBeEnabled());

      const [url] = fetchMock.callHistory
        .calls("path:/api/pulse")
        .map((call) => new URL(call.url));
      expect(url.searchParams.get("dashboard_id")).toBe("1");
      expect(url.searchParams.get("archived")).toBe("false");

      await userEvent.click(button);
      expect(
        await screen.findByRole("dialog", { name: /remove this filter/i }),
      ).toHaveTextContent("Remove this filter?");
      expect(removeParameter).not.toHaveBeenCalled();
    });

    it("removes the parameter when the user confirms in the warning dialog", async () => {
      const removeParameter = jest.fn();
      const subscription = createMockDashboardSubscription({
        parameters: [createMockParameter({ id: "filter-id" })],
      });

      setup({
        initialParameter: filterParameter,
        otherParameters: [],
        subscriptions: [subscription],
        removeParameter,
      });

      await clickRemove();
      const dialog = await screen.findByRole("dialog");
      await userEvent.click(
        await screen.findByRole("button", { name: /^Remove filter$/i }),
      );

      expect(removeParameter).toHaveBeenCalledWith("filter-id");
      expect(dialog).not.toBeInTheDocument();
    });

    it("does not remove the parameter when the user cancels the warning dialog", async () => {
      const removeParameter = jest.fn();
      const subscription = createMockDashboardSubscription({
        parameters: [createMockParameter({ id: "filter-id" })],
      });

      setup({
        initialParameter: filterParameter,
        otherParameters: [],
        subscriptions: [subscription],
        removeParameter,
      });

      await clickRemove();
      await screen.findByRole("dialog");
      await userEvent.click(screen.getByRole("button", { name: /cancel/i }));

      expect(removeParameter).not.toHaveBeenCalled();
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });

    it("ignores archived subscriptions when deciding whether to warn", async () => {
      const removeParameter = jest.fn();
      const archivedSubscription = createMockDashboardSubscription({
        archived: true,
        parameters: [createMockParameter({ id: "filter-id" })],
      });

      setup({
        initialParameter: filterParameter,
        otherParameters: [],
        subscriptions: [archivedSubscription],
        removeParameter,
      });

      await clickRemove();
      expect(removeParameter).toHaveBeenCalledWith("filter-id");
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
  });

  describe("disconnect from cards", () => {
    it("renders button when there is mapping", () => {
      const initialParameter = createMockUiParameter({
        id: "id1",
        name: "Foo",
        slug: "foo",
        sectionId: "string",
      });

      setup({
        initialParameter,
        otherParameters: [],
        hasMapping: true,
      });

      expect(screen.getByText("Disconnect from cards")).toBeInTheDocument();
    });

    it("doesn't render button when there is no mapping", () => {
      const initialParameter = createMockUiParameter({
        id: "id1",
        name: "Foo",
        slug: "foo",
        sectionId: "string",
      });

      setup({
        initialParameter,
        otherParameters: [],
        hasMapping: false,
      });

      expect(
        screen.queryByText("Disconnect from cards"),
      ).not.toBeInTheDocument();
    });
  });
});
