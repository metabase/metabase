import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, within } from "__support__/ui";
import { FormProvider } from "metabase/forms";
import type {
  ActionTestResult,
  HttpActionDefinition,
} from "metabase-types/api";
import { createMockActionTestResult } from "metabase-types/api/mocks";

import { toFormValues } from "../../hooks/use-http-request-form";
import { type FormErrors, HttpActionFormFields } from "../HttpActionForm";

import { HttpResponseEditor } from "./HttpResponseEditor";

const LOOKUP_DEAL: HttpActionDefinition = {
  request: {
    method: "GET",
    url: "https://crm.acme.com/deals/{{params.deal_id}}",
  },
  response: { result: { id: "string" } },
};

type SetupOpts = {
  definition?: HttpActionDefinition;
  testRun?: ActionTestResult;
  errors?: FormErrors;
};

function setup({
  definition = LOOKUP_DEAL,
  testRun,
  errors = {},
}: SetupOpts = {}) {
  renderWithProviders(
    <FormProvider
      initialValues={toFormValues("lookupDeal", definition)}
      onSubmit={jest.fn()}
    >
      <HttpActionFormFields errors={errors} readOnly={false}>
        <HttpResponseEditor testRun={testRun} isTestRunStale={false} />
      </HttpActionFormFields>
    </FormProvider>,
  );
}

describe("HttpResponseEditor success statuses", () => {
  it("lists what the server refuses about one of the statuses under them", () => {
    setup({
      errors: {
        "http_action.response.success_status[0]": "should be at most 599",
      },
    });

    expect(
      within(
        screen.getByRole("region", { name: "Success statuses" }),
      ).getByText("should be at most 599"),
    ).toBeInTheDocument();
  });
});

describe("HttpResponseEditor result path picker", () => {
  it("shows only the first 10 items of a list", async () => {
    setup({
      testRun: createMockActionTestResult({
        response: {
          status: 200,
          headers: {},
          body: JSON.stringify({
            items: Array.from({ length: 50 }, (_, id) => ({ id })),
          }),
          truncated: false,
        },
      }),
    });

    await userEvent.click(
      within(screen.getByRole("region", { name: "Result" })).getByRole(
        "button",
        { name: "Pick from the last test response" },
      ),
    );

    expect(
      await screen.findByRole("button", { name: "items[9]" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "items[9].id" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "items[10]" }),
    ).not.toBeInTheDocument();
    expect(screen.getByText("and 40 more")).toBeInTheDocument();
  });
});
