import userEvent from "@testing-library/user-event";
import type { FormikErrors } from "formik";

import { act, renderWithProviders, screen } from "__support__/ui";
import { Form, FormProvider } from "metabase/forms";
import { defer } from "metabase/utils/promise";
import type { SimpleEventSchema } from "metabase-types/analytics/event";
import type { DatabaseData } from "metabase-types/api";

import { DatabaseConnectionStringField } from "./DatabaseConnectionStringField";

describe("DatabaseConnectionStringField", () => {
  it("keeps the feedback for the latest input when an earlier prefill finishes late", async () => {
    const { trackSimpleEvent } = jest.requireMock<{
      trackSimpleEvent: jest.Mock<void, [SimpleEventSchema]>;
    }>("metabase/analytics");
    const prefill = defer<void | FormikErrors<DatabaseData>>();
    const initialValues = { "connection-string": "" };

    renderWithProviders(
      <FormProvider initialValues={initialValues} onSubmit={() => undefined}>
        <Form>
          <DatabaseConnectionStringField
            engineKey="mysql"
            location="admin"
            setValues={() => prefill.promise}
          />
        </Form>
      </FormProvider>,
    );

    const field = screen.getByLabelText("Connection string (optional)");
    await userEvent.click(field);
    await userEvent.paste("jdbc:mysql://user:password@localhost:3306/database");
    expect(field).toHaveValue(
      "jdbc:mysql://user:password@localhost:3306/database",
    );
    await userEvent.clear(field);
    await userEvent.paste("invalid connection string");

    expect(
      await screen.findByText("Couldn’t use this connection string."),
    ).toBeInTheDocument();

    await act(async () => prefill.resolve());

    await userEvent.tab();

    const parseEvents = trackSimpleEvent.mock.calls
      .map(([event]) => event)
      .filter(({ event }) => event.startsWith("connection_string_parsed_"));
    expect(parseEvents).toEqual([
      { event: "connection_string_parsed_failed", triggered_from: "admin" },
    ]);
  });
});
