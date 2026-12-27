import userEvent from "@testing-library/user-event";

import {
  setupListSyncableDatabaseSchemasEndpoint,
  setupListSyncableDatabaseSchemasEndpointError,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { TransformTableRemappingDatabaseSectionProps } from "metabase/plugins";
import type {
  DatabaseLocalSettingAvailability,
  DatabaseSettings,
  SchemaName,
} from "metabase-types/api";
import { createMockDatabase } from "metabase-types/api/mocks";

import { TransformTableRemappingDatabaseSection } from "./TransformTableRemappingDatabaseSection";

type UpdateDatabase =
  TransformTableRemappingDatabaseSectionProps["updateDatabase"];

type SetupOpts = {
  settings?: DatabaseSettings;
  availability?: DatabaseLocalSettingAvailability | null;
  canManage?: boolean;
  isSample?: boolean;
  schemas?: SchemaName[] | Promise<SchemaName[]>;
  schemasError?: string;
  updateDatabase?: UpdateDatabase;
};

const setup = ({
  settings = {},
  availability = { enabled: true },
  canManage = true,
  isSample = false,
  schemas = ["public", "sandbox"],
  schemasError,
  updateDatabase = jest
    .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
    .mockResolvedValue(undefined),
}: SetupOpts = {}) => {
  const database = createMockDatabase({
    id: 1,
    settings,
    "can-manage": canManage,
    is_sample: isSample,
    features: ["transforms/table"],
  });
  if (schemasError != null) {
    setupListSyncableDatabaseSchemasEndpointError(database.id, schemasError);
  } else {
    setupListSyncableDatabaseSchemasEndpoint(database.id, schemas);
  }
  renderWithProviders(
    <TransformTableRemappingDatabaseSection
      database={database}
      settingsAvailable={
        availability != null
          ? { "database-transform-table-remapping-enabled": availability }
          : undefined
      }
      updateDatabase={updateDatabase}
    />,
  );
  return { updateDatabase };
};

const getToggle = () =>
  screen.getByRole("switch", { name: "Remap the target tables of transforms" });

const findSchemaSelect = () =>
  screen.findByRole("combobox", { name: "Schema for replacement tables" });

describe("TransformTableRemappingDatabaseSection", () => {
  it("renders nothing when the database can't have the setting", () => {
    setup({
      availability: {
        enabled: false,
        reasons: [{ key: "driver-feature-missing", message: "No schemas" }],
      },
    });

    expect(
      screen.queryByTestId("transform-table-remapping-database-section"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing until it is known whether the database can have the setting", () => {
    setup({ availability: null });

    expect(
      screen.queryByTestId("transform-table-remapping-database-section"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing for people who can't manage the database", () => {
    setup({ canManage: false });

    expect(
      screen.queryByTestId("transform-table-remapping-database-section"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing for a database that can't run transforms", () => {
    setup({ isSample: true });

    expect(
      screen.queryByTestId("transform-table-remapping-database-section"),
    ).not.toBeInTheDocument();
  });

  it("turns remapping on, with no schema to choose while it is off", async () => {
    const { updateDatabase } = setup();

    expect(getToggle()).not.toBeChecked();
    expect(
      screen.queryByText("Schema for replacement tables"),
    ).not.toBeInTheDocument();
    await userEvent.click(getToggle());

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-table-remapping-enabled": true },
    });
  });

  it("saves the schema that is picked", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-table-remapping-enabled": true },
    });

    expect(
      screen.getByText(
        "Transforms can't run where table remapping is on until you choose a schema.",
      ),
    ).toBeInTheDocument();
    await userEvent.click(await findSchemaSelect());
    await userEvent.click(
      await screen.findByRole("option", { name: "sandbox" }),
    );

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-table-remapping-schema": "sandbox" },
    });
  });

  it("saves the name of a schema that does not exist yet", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-table-remapping-enabled": true },
    });

    await userEvent.type(await findSchemaSelect(), " mb_dev ");
    await userEvent.click(
      await screen.findByRole("option", { name: "Use mb_dev" }),
    );

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-table-remapping-schema": "mb_dev" },
    });
  });

  it("saves the typed name on Enter, not another schema that contains it", async () => {
    const { updateDatabase } = setup({
      settings: { "database-transform-table-remapping-enabled": true },
      schemas: ["public", "mb_dev_old"],
    });

    await userEvent.type(await findSchemaSelect(), "mb_dev{Enter}");

    expect(updateDatabase).toHaveBeenCalledTimes(1);
    expect(updateDatabase).toHaveBeenCalledWith({
      id: 1,
      settings: { "database-transform-table-remapping-schema": "mb_dev" },
    });
  });

  it.each(["sandbox{Enter}", "{Backspace}{Enter}"])(
    "keeps the saved schema when it is typed again or cleared: %s",
    async (keys) => {
      const { updateDatabase } = setup({
        settings: {
          "database-transform-table-remapping-enabled": true,
          "database-transform-table-remapping-schema": "sandbox",
        },
      });

      await userEvent.click(await findSchemaSelect());
      await screen.findByRole("option", { name: "public" });
      await userEvent.keyboard(keys);
      await userEvent.tab();

      expect(updateDatabase).not.toHaveBeenCalled();
      expect(await findSchemaSelect()).toHaveValue("sandbox");
    },
  );

  it("shows what was saved while the schemas are still loading", async () => {
    let finishLoading = (_schemas: SchemaName[]) => {};
    setup({
      schemas: new Promise((resolve) => {
        finishLoading = resolve;
      }),
    });

    await userEvent.click(getToggle());

    expect(getToggle()).toBeChecked();
    expect(await screen.findByTestId("schemas-loader")).toBeInTheDocument();
    await userEvent.type(await findSchemaSelect(), "mb_dev{Enter}");
    await userEvent.tab();

    expect(await findSchemaSelect()).toHaveValue("mb_dev");

    finishLoading(["public"]);
    await waitFor(() =>
      expect(screen.queryByTestId("schemas-loader")).not.toBeInTheDocument(),
    );
    expect(await findSchemaSelect()).toHaveValue("mb_dev");
  });

  it("can't be changed while a change is being saved", async () => {
    const { updateDatabase } = setup({
      updateDatabase: jest
        .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
        .mockReturnValue(new Promise(() => undefined)),
    });

    await userEvent.click(getToggle());

    expect(getToggle()).toBeDisabled();
    expect(updateDatabase).toHaveBeenCalledTimes(1);
  });

  it("shows the saved schema", async () => {
    setup({
      settings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": "mb_dev",
      },
    });

    expect(getToggle()).toBeChecked();
    expect(await findSchemaSelect()).toHaveValue("mb_dev");
  });

  it("shows why the schemas could not be loaded, and keeps the saved one", async () => {
    setup({
      settings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": "mb_dev",
      },
      schemasError: "No connection",
    });

    expect(await screen.findByText("No connection")).toBeInTheDocument();
    expect(await findSchemaSelect()).toHaveValue("mb_dev");
  });

  it("shows why a change was not saved", async () => {
    setup({
      updateDatabase: jest
        .fn<ReturnType<UpdateDatabase>, Parameters<UpdateDatabase>>()
        .mockRejectedValue({ data: { message: "Not allowed" } }),
    });

    await userEvent.click(getToggle());

    expect(await screen.findByText("Not allowed")).toBeInTheDocument();
    expect(getToggle()).not.toBeChecked();
    expect(getToggle()).toBeEnabled();
  });
});
