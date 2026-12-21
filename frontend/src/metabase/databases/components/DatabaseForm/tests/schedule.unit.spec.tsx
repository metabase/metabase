import { within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";

import { screen, waitFor } from "__support__/ui";

import { setup } from "./setup";

const fillConnection = async () => {
  await userEvent.type(screen.getByLabelText("Display name"), "My DB");
  await userEvent.type(
    screen.getByLabelText("Connection String"),
    "file:/somewhere",
  );
};

const openAdvancedOptions = async () => {
  await userEvent.click(screen.getByText("Show advanced options"));
};

// Enabling "Choose when syncs and scans happen" (let-user-control-scheduling) flips is_full_sync to false, which
// reveals the sync/cache schedule controls in their "none" (Never) state.
const enableScheduling = async () => {
  await userEvent.click(
    screen.getByLabelText(/Choose when syncs and scans happen/),
  );
};

const chooseScheduleMode = async (current: string, next: string) => {
  await userEvent.click(await screen.findByDisplayValue(current));
  const listbox = await screen.findByRole("listbox");
  await userEvent.click(within(listbox).getByText(next));
};

const save = async () => {
  const saveButton = screen.getByRole("button", { name: "Save" });
  await waitFor(() => expect(saveButton).toBeEnabled());
  await userEvent.click(saveButton);
};

describe("DatabaseForm scheduling", () => {
  it("submits auto_run_queries=false when 'Rerun queries' is turned off (metabase#13187)", async () => {
    const { onSubmit } = await setup();
    await fillConnection();
    await openAdvancedOptions();

    await userEvent.click(
      screen.getByLabelText(/Rerun queries for simple explorations/),
    );

    await save();
    await waitFor(() => {
      expect(onSubmit).toHaveBeenCalledWith(
        expect.objectContaining({ auto_run_queries: false }),
      );
    });
  });

  it("submits is_full_sync=false when the user takes control of scheduling", async () => {
    const { onSubmit } = await setup();
    await fillConnection();
    await openAdvancedOptions();

    await enableScheduling();

    await save();
    await waitFor(() => {
      expect(onSubmit).toHaveBeenCalledWith(
        expect.objectContaining({ is_full_sync: false, is_on_demand: false }),
      );
    });
  });

  it("submits is_on_demand=true for 'Only when adding a new filter widget' (metabase#57198)", async () => {
    const { onSubmit } = await setup();
    await fillConnection();
    await openAdvancedOptions();
    await enableScheduling();

    await chooseScheduleMode(
      "Never, I'll do this manually if I need to",
      "Only when adding a new filter widget",
    );

    await save();
    await waitFor(() => {
      expect(onSubmit).toHaveBeenCalledWith(
        expect.objectContaining({ is_full_sync: false, is_on_demand: true }),
      );
    });
  });

  it("submits a daily cache schedule for 'Regularly, on a schedule' (metabase#57198)", async () => {
    const { onSubmit } = await setup();
    await fillConnection();
    await openAdvancedOptions();
    await enableScheduling();

    await chooseScheduleMode(
      "Never, I'll do this manually if I need to",
      "Regularly, on a schedule",
    );

    await save();
    await waitFor(() => {
      expect(onSubmit).toHaveBeenCalledWith(
        expect.objectContaining({
          is_full_sync: true,
          is_on_demand: false,
          schedules: expect.objectContaining({
            cache_field_values: expect.objectContaining({
              schedule_type: "daily",
            }),
          }),
        }),
      );
    });
  });

  it("renders the saved cache schedule mode for an existing database (round-trip)", async () => {
    await setup({
      initialValues: {
        id: 1,
        name: "My DB",
        details: {
          db: "file:/somewhere",
          "let-user-control-scheduling": true,
        },
        is_full_sync: false,
        is_on_demand: true,
      },
    });
    await openAdvancedOptions();

    expect(
      await screen.findByDisplayValue("Only when adding a new filter widget"),
    ).toBeInTheDocument();
  });

  it("disables the schedule pickers and submits database-enable-scheduled-sync=false when 'Database syncing' is turned off", async () => {
    const { onSubmit } = await setup();
    await fillConnection();
    await openAdvancedOptions();
    await enableScheduling();

    const syncToggle = screen.getByLabelText(/Database syncing/);
    expect(syncToggle).toBeChecked();
    expect(screen.getByTestId("select-frequency")).toBeEnabled();

    await userEvent.click(syncToggle);

    expect(syncToggle).not.toBeChecked();
    expect(screen.getByTestId("select-frequency")).toBeDisabled();
    expect(screen.getByTestId("select-time")).toBeDisabled();
    within(screen.getByTestId("select-am-pm"))
      .getAllByRole("radio")
      .forEach((radio) => expect(radio).toBeDisabled());

    await save();
    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(onSubmit).toHaveBeenCalledWith(
      expect.objectContaining({
        settings: { "database-enable-scheduled-sync": false },
      }),
    );
  });

  it("renders disabled scheduled sync on an existing database and submits only the sync setting when re-enabled", async () => {
    const { onSubmit } = await setup({
      initialValues: {
        id: 1,
        name: "My DB",
        details: {
          db: "file:/somewhere",
          "let-user-control-scheduling": true,
        },
        schedules: {
          metadata_sync: {
            schedule_type: "hourly",
            schedule_minute: 15,
            schedule_hour: null,
            schedule_day: null,
            schedule_frame: null,
          },
        },
        settings: {
          "database-enable-scheduled-sync": false,
          "database-enable-actions": true,
        },
      },
    });
    await openAdvancedOptions();

    const syncField = screen.getByTestId("database-sync-schedule-field");
    const syncToggle = within(syncField).getByLabelText(/Database syncing/);
    expect(syncToggle).not.toBeChecked();
    expect(within(syncField).getByTestId("select-frequency")).toBeDisabled();
    expect(within(syncField).getByTestId("select-minute")).toBeDisabled();

    const saveButton = screen.getByRole("button", { name: "Save changes" });
    expect(saveButton).toBeDisabled();

    await userEvent.click(syncToggle);

    expect(syncToggle).toBeChecked();
    expect(within(syncField).getByTestId("select-frequency")).toBeEnabled();
    expect(within(syncField).getByTestId("select-minute")).toBeEnabled();
    await waitFor(() => expect(saveButton).toBeEnabled());

    await userEvent.click(saveButton);
    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(onSubmit.mock.calls[0]?.[0]?.settings).toEqual({
      "database-enable-scheduled-sync": true,
    });
  });

  it("does not re-submit unrelated keys from database.settings when editing other fields", async () => {
    const { onSubmit } = await setup({
      initialValues: {
        id: 1,
        name: "My DB",
        details: {
          db: "file:/somewhere",
        },
        settings: {
          "database-enable-actions": true,
        },
      },
    });

    const nameInput = screen.getByLabelText("Display name");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Renamed DB");

    const saveButton = screen.getByRole("button", { name: "Save changes" });
    await waitFor(() => expect(saveButton).toBeEnabled());
    await userEvent.click(saveButton);

    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(onSubmit.mock.calls[0]?.[0]?.settings).toBeUndefined();
  });

  it("omits settings when 'Choose when syncs and scans happen' is turned off so the backend restores default sync", async () => {
    const { onSubmit } = await setup({
      initialValues: {
        id: 1,
        name: "My DB",
        details: {
          db: "file:/somewhere",
          "let-user-control-scheduling": true,
        },
        settings: {
          "database-enable-scheduled-sync": false,
          "database-enable-actions": true,
        },
      },
    });
    await openAdvancedOptions();

    await enableScheduling();

    const saveButton = screen.getByRole("button", { name: "Save changes" });
    await waitFor(() => expect(saveButton).toBeEnabled());
    await userEvent.click(saveButton);

    await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
    expect(onSubmit.mock.calls[0]?.[0]?.settings).toBeUndefined();
    expect(
      onSubmit.mock.calls[0]?.[0]?.details?.["let-user-control-scheduling"],
    ).toBe(false);
  });

  it("preserves disabled scheduled sync and clean state if 'Choose when syncs and scans happen' is toggled off and back on", async () => {
    await setup({
      initialValues: {
        id: 1,
        name: "My DB",
        details: {
          db: "file:/somewhere",
          "let-user-control-scheduling": true,
        },
        is_full_sync: false,
        is_on_demand: false,
        settings: {
          "database-enable-scheduled-sync": false,
        },
      },
    });
    await openAdvancedOptions();

    const saveButton = screen.getByRole("button", { name: "Save changes" });
    expect(saveButton).toBeDisabled();

    await enableScheduling();
    await waitFor(() => expect(saveButton).toBeEnabled());

    await enableScheduling();
    const syncToggle = screen.getByLabelText(/Database syncing/);
    expect(syncToggle).not.toBeChecked();
    await waitFor(() => expect(saveButton).toBeDisabled());
  });

  it("treats toggling 'Database syncing' off and back on as clean on an existing database", async () => {
    await setup({
      initialValues: {
        id: 1,
        name: "My DB",
        details: {
          db: "file:/somewhere",
          "let-user-control-scheduling": true,
        },
      },
    });
    await openAdvancedOptions();

    const saveButton = screen.getByRole("button", { name: "Save changes" });
    const syncToggle = screen.getByLabelText(/Database syncing/);
    expect(saveButton).toBeDisabled();

    await userEvent.click(syncToggle);
    await waitFor(() => expect(saveButton).toBeEnabled());

    await userEvent.click(syncToggle);
    await waitFor(() => expect(saveButton).toBeDisabled());
  });
});
