import userEvent from "@testing-library/user-event";

import {
  getBrokenUpTextMatcher,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import * as embedLib from "metabase/embedding/lib/embed";
import type { EmbedResourceParameter } from "metabase/embedding/types";
import { createMockDashboard } from "metabase-types/api/mocks";

import { StaticEmbedSetupPane } from "../StaticEmbedSetupPane";

import { getMockResource, selectServerCodeLanguage, setup } from "./setup";

const DATE_PARAMETER_MOCK = {
  id: "5cd742ef",
  name: "Month and Year",
  slug: "month_and_year",
  type: "date/month-year",
};

describe("Static Embed Setup phase", () => {
  describe.each([
    {
      resourceType: "dashboard" as const,
    },
    {
      resourceType: "question" as const,
    },
  ])("$resourceType", ({ resourceType }) => {
    describe("EmbedModalContentStatusBar", () => {
      it(`should render actions banner for non-published ${resourceType}`, async () => {
        const { onUpdateEnableEmbedding } = await setup({
          props: {
            resourceType,
          },
        });

        expect(
          screen.getByText(
            `You will need to publish this ${resourceType} before you can embed it in another application.`,
          ),
        ).toBeVisible();

        const button = screen.getByRole("button", {
          name: "Publish",
        });
        expect(button).toBeVisible();

        await userEvent.click(button);

        expect(onUpdateEnableEmbedding).toHaveBeenLastCalledWith(true);
      });

      it(`should render actions banner for published ${resourceType}`, async () => {
        const { onUpdateEnableEmbedding } = await setup({
          props: {
            resource: getMockResource(resourceType, true),
            resourceType,
          },
        });

        expect(
          screen.getByText(
            `This ${resourceType} is published and ready to be embedded.`,
          ),
        ).toBeVisible();

        const button = screen.getByRole("button", {
          name: "Unpublish",
        });
        expect(button).toBeVisible();

        await userEvent.click(button);

        expect(onUpdateEnableEmbedding).toHaveBeenLastCalledWith(false);
      });
    });

    describe("Overview tab", () => {
      it("should render content", async () => {
        await setup({
          props: {
            resourceType,
          },
          activeTab: "Overview",
        });

        expect(
          await screen.findByText("Setting up a static embed"),
        ).toBeVisible();

        expect(
          screen.getByText(
            `To embed this ${resourceType} in your application you’ll just need to publish it, and paste these code snippets in the proper places in your app.`,
          ),
        ).toBeVisible();

        const link = screen.getByRole("link", {
          name: "documentation",
        });
        expect(link).toBeVisible();
        expect(link).toHaveAttribute(
          "href",
          "https://www.metabase.com/docs/latest/embedding/guest-embedding.html?utm_source=product&utm_medium=docs&utm_campaign=embedding-static&utm_content=static-embed-settings-overview&source_plan=oss",
        );

        expect(
          screen.getByText(
            "Insert this code snippet in your server code to generate the signed embedding URL",
          ),
        ).toBeVisible();

        expect(
          screen.getByText(
            "Then insert this code snippet in your HTML template or single page app.",
          ),
        ).toBeVisible();
      });

      if (resourceType === "dashboard") {
        it("should render dashboard-specific content", async () => {
          await setup({
            props: {
              resourceType,
            },
            activeTab: "Overview",
          });

          expect(
            await screen.findByText(
              "You can also hide or lock any of the dashboard’s parameters.",
            ),
          ).toBeVisible();
        });
      }

      it("should select proper client code language on server code option change", async () => {
        await setup({
          props: {
            resourceType,
          },
          activeTab: "Overview",
        });

        await selectServerCodeLanguage({
          newLanguage: "Ruby",
        });

        await waitFor(() => {
          expect(
            screen.getByTestId("embed-frontend-select-button"),
          ).toHaveValue("ERB");
        });
      });
    });

    describe("Parameters tab", () => {
      it("should render Code preview mode by default", async () => {
        await setup({
          props: {
            resourceType,
            resource: getMockResource(resourceType),
          },
          activeTab: "Parameters",
        });

        expect(screen.getByLabelText("Code")).toBeChecked();

        expect(screen.getByTestId("text-editor-mock")).toHaveTextContent(
          `// you will need to install via 'npm install jsonwebtoken' or in your package.json const jwt = require("jsonwebtoken"); const METABASE_SITE_URL = "http://localhost:3000"; const METABASE_SECRET_KEY = "my_super_secret_key"; const payload = { resource: { ${resourceType}: 1 }, params: {}, exp: Math.round(Date.now() / 1000) + (10 * 60) // 10 minute expiration }; const token = jwt.sign(payload, METABASE_SECRET_KEY); const iframeUrl = METABASE_SITE_URL + "/embed/${resourceType}/" + token + "#bordered=true&titled=true";`,
        );
      });

      it("should render preview iframe in Preview mode", async () => {
        await setup({
          props: {
            resourceType,
            resource: getMockResource(resourceType),
          },
          activeTab: "Parameters",
        });

        await userEvent.click(screen.getByText("Preview"));

        expect(screen.getByTestId("embed-preview-iframe")).toBeVisible();
      });

      it("should not sign the preview URL again when the parameters are passed again with the same values (metabase#46378)", async () => {
        const signPreviewUrlSpy = jest.spyOn(
          embedLib,
          "getSignedPreviewUrlWithoutHash",
        );
        const resource = {
          ...getMockResource(resourceType),
          embedding_params: { [DATE_PARAMETER_MOCK.slug]: "locked" as const },
        };
        const { rerender, onUpdateEmbeddingParams, onUpdateEnableEmbedding } =
          await setup({
            props: {
              resourceType,
              resource,
              resourceParameters: [DATE_PARAMETER_MOCK],
            },
            activeTab: "Parameters",
          });
        const renderWithParameters = (
          resourceParameters: EmbedResourceParameter[],
        ) =>
          rerender(
            <StaticEmbedSetupPane
              resource={resource}
              resourceType={resourceType}
              resourceParameters={resourceParameters}
              onUpdateEmbeddingParams={onUpdateEmbeddingParams}
              onUpdateEnableEmbedding={onUpdateEnableEmbedding}
            />,
          );

        const initialPreviewUrl = (
          await screen.findByTestId("embed-preview-iframe")
        ).getAttribute("src");
        expect(signPreviewUrlSpy).toHaveBeenCalledTimes(1);

        renderWithParameters([{ ...DATE_PARAMETER_MOCK }]);
        expect(signPreviewUrlSpy).toHaveBeenCalledTimes(1);

        renderWithParameters([
          { ...DATE_PARAMETER_MOCK, required: true, default: "2024-01" },
        ]);
        expect(signPreviewUrlSpy).toHaveBeenCalledTimes(2);
        await waitFor(() =>
          expect(
            screen.getByTestId("embed-preview-iframe"),
          ).not.toHaveAttribute("src", initialPreviewUrl),
        );

        signPreviewUrlSpy.mockRestore();
      });

      it("should render message if there are no parameters", async () => {
        await setup({
          props: {
            resourceType,
            resource: getMockResource(resourceType),
          },
          activeTab: "Parameters",
        });

        expect(
          screen.getByText(
            `This ${resourceType} doesn't have any parameters to configure yet.`,
          ),
        ).toBeVisible();
      });

      if (resourceType === "dashboard") {
        it("should render unsaved parameters", async () => {
          await setup({
            props: {
              resourceParameters: [
                {
                  id: "my_param",
                  name: "My param",
                  slug: "my_param",
                  type: "category",
                },
              ],
            },
            activeTab: "Parameters",
          });

          expect(screen.getByText("My param")).toBeInTheDocument();
          expect(screen.getByLabelText("My param")).toHaveValue("Disabled");
        });

        it("should render saved parameters", async () => {
          await setup({
            props: {
              resource: {
                ...createMockDashboard(),
                embedding_params: {
                  my_param: "locked",
                },
              },
              resourceParameters: [
                {
                  id: "my_param",
                  name: "My param",
                  slug: "my_param",
                  type: "category",
                },
              ],
            },
            activeTab: "Parameters",
          });

          const parametersSection = screen.getByLabelText(
            "Configuring parameters",
          );
          expect(
            within(parametersSection).getByText("My param"),
          ).toBeInTheDocument();
          expect(
            within(parametersSection).getByLabelText("My param"),
          ).toHaveValue("Locked");
        });

        it("should only render valid parameters", async () => {
          await setup({
            props: {
              resource: {
                ...createMockDashboard(),
                embedding_params: {
                  old_param: "locked",
                },
              },
              resourceParameters: [
                {
                  id: "my_param",
                  name: "My param",
                  slug: "my_param",
                  type: "category",
                },
              ],
            },
            activeTab: "Parameters",
          });

          expect(screen.getByText("My param")).toBeInTheDocument();
          expect(screen.getByLabelText("My param")).toHaveValue("Disabled");
        });

        it("should update a card with only valid parameters", async () => {
          const { onUpdateEmbeddingParams } = await setup({
            props: {
              resource: {
                ...createMockDashboard(),
                enable_embedding: true,
                embedding_params: {
                  old_param: "locked",
                },
              },
              resourceParameters: [
                {
                  id: "my_param",
                  name: "My param",
                  slug: "my_param",
                  type: "category",
                },
              ],
            },
            activeTab: "Parameters",
          });

          expect(screen.getByText("My param")).toBeInTheDocument();
          expect(screen.getByLabelText("My param")).toHaveValue("Disabled");

          await userEvent.click(screen.getByLabelText("My param"));

          await userEvent.click(screen.getByText("Locked"));

          await userEvent.click(
            screen.getByRole("button", { name: "Publish changes" }),
          );

          await waitFor(() =>
            expect(onUpdateEmbeddingParams).toHaveBeenCalledWith({
              my_param: "locked",
            }),
          );
        });

        it("should highlight changed code on parameters change", async () => {
          await setup({
            props: {
              resourceType,
              resource: getMockResource(resourceType),
              resourceParameters: [DATE_PARAMETER_MOCK],
            },
            activeTab: "Parameters",
          });

          await userEvent.click(
            screen.getByLabelText(DATE_PARAMETER_MOCK.name),
          );

          await userEvent.click(screen.getByText("Locked"));

          expect(
            screen.getByText(
              "In addition to publishing changes, update the params in the payload, like this:",
            ),
          ).toBeVisible();

          expect(screen.getByTestId("text-editor-mock")).toHaveTextContent(
            `params: { "${DATE_PARAMETER_MOCK.slug}": [] }`,
          );
        });

        it("should highlight changed code on locked parameter value change", async () => {
          await setup({
            props: {
              resourceType,
              resource: {
                ...createMockDashboard(),
                embedding_params: {
                  month_and_year: "locked",
                },
              },
              resourceParameters: [DATE_PARAMETER_MOCK],
            },
            activeTab: "Parameters",
          });

          await userEvent.click(
            within(
              screen.getByLabelText("Previewing locked parameters"),
            ).getByRole("button", { name: DATE_PARAMETER_MOCK.name }),
          );

          await userEvent.click(screen.getByText("Feb"));

          await userEvent.click(screen.getByText("Code"));

          expect(
            screen.getByTestId("text-editor-mock-highlighted-code"),
          ).toHaveTextContent(
            `params: { "${
              DATE_PARAMETER_MOCK.slug
            }": "${new Date().getFullYear()}-02" }`,
          );
        });
      }
    });

    describe("Look and Feel tab", () => {
      it("should render link to documentation", async () => {
        await setup({
          props: {
            resourceType,
          },
          activeTab: "Look and Feel",
        });

        expect(screen.getByText("Customizing look and feel")).toBeVisible();

        const link = screen.getByRole("link", {
          name: "documentation",
        });
        expect(link).toBeVisible();
        expect(link).toHaveAttribute(
          "href",
          "https://www.metabase.com/docs/latest/embedding/guest-embedding.html?utm_source=product&utm_medium=docs&utm_campaign=embedding-static&utm_content=static-embed-settings-look-and-feel&source_plan=oss#customizing-appearance-of-guest-embeds",
        );
      });

      it("should render Code mode by default", async () => {
        const resource = getMockResource(resourceType);
        await setup({
          props: {
            resourceType,
            resource,
          },
          activeTab: "Look and Feel",
        });

        expect(screen.getByLabelText("Code")).toBeChecked();

        expect(screen.getByTestId("text-editor-mock")).toHaveTextContent(
          `// you will need to install via 'npm install jsonwebtoken' or in your package.json const jwt = require("jsonwebtoken"); const METABASE_SITE_URL = "http://localhost:3000"; const METABASE_SECRET_KEY = "my_super_secret_key"; const payload = { resource: { ${resourceType}: ${resource.id} }, params: {}, exp: Math.round(Date.now() / 1000) + (10 * 60) // 10 minute expiration }; const token = jwt.sign(payload, METABASE_SECRET_KEY); const iframeUrl = METABASE_SITE_URL + "/embed/${resourceType}/" + token + "#bordered=true&titled=true";`,
        );
      });

      it("should render preview iframe in Preview mode", async () => {
        await setup({
          props: {
            resourceType,
          },
          activeTab: "Look and Feel",
        });

        await userEvent.click(screen.getByText("Preview"));

        expect(screen.getByTestId("embed-preview-iframe")).toBeVisible();
      });

      it("should highlight changed code on settings change", async () => {
        await setup({
          props: {
            resourceType,
          },
          activeTab: "Look and Feel",
        });

        await userEvent.click(screen.getByText("Dark"));

        expect(
          screen.getByText("Here’s the code you’ll need to alter:"),
        ).toBeVisible();

        expect(screen.getByTestId("text-editor-mock")).toHaveTextContent(
          `"#theme=night&bordered=true&titled=true"`,
        );

        await userEvent.click(
          screen.getByText(
            resourceType === "dashboard" ? "Dashboard title" : "Question title",
          ),
        );

        expect(screen.getByTestId("text-editor-mock")).toHaveTextContent(
          `"#theme=night&bordered=true&titled=false"`,
        );
      });

      it("should not render Font selector", async () => {
        await setup({
          props: {
            resourceType,
          },
          activeTab: "Look and Feel",
        });

        expect(
          screen.getByText(
            getBrokenUpTextMatcher("You can change the font with a paid plan."),
          ),
        ).toBeVisible();

        const link = within(
          screen.getByLabelText("Customizing look and feel"),
        ).getByRole("link", {
          name: "a paid plan",
        });
        expect(link).toBeVisible();
        expect(link).toHaveAttribute(
          "href",
          "https://www.metabase.com/upgrade?utm_source=product&utm_medium=upsell&utm_campaign=embedding-static-font&utm_content=static-embed-settings-look-and-feel&source_plan=oss",
        );
      });

      it('should render "Powered by Metabase" banner caption', async () => {
        await setup({
          props: {},
          activeTab: "Look and Feel",
        });

        expect(screen.getByText("Removing the banner")).toBeVisible();

        expect(
          screen.getByText(
            "The “Powered by Metabase” banner appears on all guest embeds created with your current version. Upgrade to remove it (and customize a lot more)",
          ),
        ).toBeVisible();

        const link = within(
          screen.getByLabelText("Removing the banner"),
        ).getByRole("link", {
          name: "Upgrade plan",
        });
        expect(link).toBeVisible();
        expect(link).toHaveAttribute(
          "href",
          "https://www.metabase.com/upgrade?utm_source=product&utm_medium=upsell&utm_campaign=remove-mb-branding&utm_content=static-embed-settings-look-and-feel&source_plan=oss",
        );
      });
    });
  });

  it("should render Dashboard background option", async () => {
    await setup({
      props: { resourceType: "dashboard" },
      activeTab: "Look and Feel",
    });

    expect(screen.getByText("Dashboard background")).toBeVisible();
    expect(
      within(screen.getByTestId("embed-backend")).getByTestId(
        "text-editor-mock",
      ),
    ).toHaveTextContent("#bordered=true&titled=true");
    await userEvent.click(screen.getByText("Dashboard background"));

    expect(
      within(screen.getByTestId("embed-backend")).getByTestId(
        "text-editor-mock-highlighted-code",
      ),
    ).toHaveTextContent("#background=false&bordered=true&titled=true");
  });

  it("should not render Question background option", async () => {
    await setup({
      props: { resourceType: "question" },
      activeTab: "Look and Feel",
    });

    expect(screen.queryByText("Question")).not.toBeInTheDocument();
  });

  it("should preserve selected preview mode selection on tabs navigation", async () => {
    await setup({
      props: {},
      activeTab: "Parameters",
    });

    await userEvent.click(screen.getByText("Preview"));

    await userEvent.click(
      screen.getByRole("tab", {
        name: "Look and Feel",
      }),
    );

    expect(screen.getByText("Customizing look and feel")).toBeVisible();

    expect(screen.getByLabelText("Preview")).toBeChecked();

    await userEvent.click(
      screen.getByRole("tab", {
        name: "Parameters",
      }),
    );

    expect(
      screen.getByText(
        "This dashboard doesn't have any parameters to configure yet.",
      ),
    ).toBeVisible();

    expect(screen.getByLabelText("Preview")).toBeChecked();
  });

  it("should preserve selected code language selection on tabs navigation", async () => {
    await setup({
      props: {},
      activeTab: "Overview",
    });

    await selectServerCodeLanguage({
      newLanguage: "Python",
    });

    await userEvent.click(
      screen.getByRole("tab", {
        name: "Parameters",
      }),
    );

    expect(screen.getByTestId("embed-backend-select-button")).toHaveValue(
      "Python",
    );

    await userEvent.click(
      screen.getByRole("tab", {
        name: "Look and Feel",
      }),
    );

    expect(screen.getByTestId("embed-backend-select-button")).toHaveValue(
      "Python",
    );
  });

  it("should preserve highlighted code on tabs navigation", async () => {
    await setup({
      props: {
        resource: createMockDashboard(),
        resourceParameters: [DATE_PARAMETER_MOCK],
      },
      activeTab: "Parameters",
    });

    await userEvent.click(screen.getByLabelText(DATE_PARAMETER_MOCK.name));

    await userEvent.click(screen.getByText("Locked"));

    const parametersChangedCode = `params: { "${DATE_PARAMETER_MOCK.slug}": [] }`;

    expect(
      screen.getByTestId("text-editor-mock-highlighted-code"),
    ).toHaveTextContent(parametersChangedCode);

    await userEvent.click(
      screen.getByRole("tab", {
        name: "Look and Feel",
      }),
    );

    expect(
      screen.getByTestId("text-editor-mock-highlighted-code"),
    ).toHaveTextContent(`params: { "${DATE_PARAMETER_MOCK.slug}": [] }`);

    await userEvent.click(screen.getByText("Dark"));

    const appearanceChangedCode = `"#theme=night&bordered=true&titled=true"`;

    expect(
      screen.getByTestId("text-editor-mock-highlighted-code"),
    ).toHaveTextContent(`${parametersChangedCode},${appearanceChangedCode}`);

    await userEvent.click(
      screen.getByRole("tab", {
        name: "Overview",
      }),
    );

    expect(
      within(screen.getByTestId("embed-backend")).getByTestId(
        "text-editor-mock-highlighted-code",
      ),
    ).toHaveTextContent(`${parametersChangedCode},${appearanceChangedCode}`);
  });

  it("should not display changes after parameters reset to initial values", async () => {
    await setup({
      props: {
        resource: {
          ...createMockDashboard({
            enable_embedding: true,
          }),
          embedding_params: {
            my_param: "locked",
          },
        },
        resourceParameters: [
          {
            id: "my_param",
            name: "My param",
            slug: "my_param",
            type: "category",
          },
          {
            id: "my_other_param",
            name: "My other param",
            slug: "my_other_param",
            type: "category",
          },
        ],
      },
      activeTab: "Parameters",
    });

    const parametersTypeSection = screen.getByLabelText(
      "Configuring parameters",
    );

    await userEvent.click(
      within(parametersTypeSection).getByLabelText("My other param"),
    );

    await userEvent.click(
      within(await screen.findByRole("listbox")).getByText("Locked"),
    );

    expect(
      screen.getByRole("button", {
        name: "Discard changes",
      }),
    ).toBeVisible();

    await userEvent.click(
      within(parametersTypeSection).getByLabelText("My other param"),
    );

    await userEvent.click(
      within(await screen.findByRole("listbox")).getByText("Disabled"),
    );

    expect(
      screen.queryByRole("button", {
        name: "Discard changes",
      }),
    ).not.toBeInTheDocument();
  });
});
