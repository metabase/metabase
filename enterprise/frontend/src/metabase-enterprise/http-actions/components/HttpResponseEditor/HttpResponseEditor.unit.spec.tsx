import userEvent from "@testing-library/user-event";

import { screen, within } from "__support__/ui";
import type {
  ActionTestResult,
  HttpActionDefinition,
} from "metabase-types/api";
import { createMockActionTestResult } from "metabase-types/api/mocks";

import { toFormValues } from "../../hooks/use-http-request-form";
import type { FormErrors } from "../HttpActionForm";
import { renderFormFields } from "../HttpActionForm/tests/setup";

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
  renderFormFields(
    <HttpResponseEditor testRun={testRun} isTestRunStale={false} />,
    { initialValues: toFormValues("lookupDeal", definition), errors },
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

describe("HttpResponseEditor result fields", () => {
  it("says in plain text that the app gets an empty result until a field is added, which brings the column names", async () => {
    setup({ definition: { ...LOOKUP_DEAL, response: {} } });
    const result = screen.getByRole("region", { name: "Result" });
    const emptyMessage = "No result fields. The app gets an empty result.";

    expect(within(result).getByText(emptyMessage)).toBeInTheDocument();
    expect(
      within(result).queryByRole("img", { name: "Empty dashboard" }),
    ).not.toBeInTheDocument();
    expect(within(result).queryByText("Path")).not.toBeInTheDocument();

    await userEvent.click(
      within(result).getByRole("button", { name: /Add field/ }),
    );

    expect(within(result).queryByText(emptyMessage)).not.toBeInTheDocument();
    expect(within(result).getByText("Path")).toBeInTheDocument();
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

  it("opens on a deeply nested response and keeps the editor on screen", async () => {
    const depth = 1000;
    setup({
      testRun: createMockActionTestResult({
        response: {
          status: 200,
          headers: {},
          body: "[".repeat(depth) + "1" + "]".repeat(depth),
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
      await screen.findByRole("button", { name: "[0]" }),
    ).toBeInTheDocument();
    expect(screen.getByRole("region", { name: "Result" })).toBeInTheDocument();
  });

  it("offers paths 20 levels deep, and shows what is deeper as a value", async () => {
    const depth = 25;
    setup({
      testRun: createMockActionTestResult({
        response: {
          status: 200,
          headers: {},
          body: "[".repeat(depth) + "1" + "]".repeat(depth),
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
      await screen.findByRole("button", { name: "[0]".repeat(20) }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "[0]".repeat(21) }),
    ).not.toBeInTheDocument();
    expect(screen.getByText("[[[[[1]]]]]")).toBeInTheDocument();
  });

  it("shows only the first 100 fields of an object", async () => {
    setup({
      testRun: createMockActionTestResult({
        response: {
          status: 200,
          headers: {},
          body: JSON.stringify(
            Object.fromEntries(
              Array.from({ length: 150 }, (_, index) => [`f${index}`, index]),
            ),
          ),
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
      await screen.findByRole("button", { name: "f99" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "f100" }),
    ).not.toBeInTheDocument();
    expect(screen.getByText("and 50 more")).toBeInTheDocument();
  });
});
