import userEvent from "@testing-library/user-event";

import { screen, within } from "__support__/ui";

import { getLastHomepageSettingSettingCall, setup } from "./setup";

describe("EmbedHomepage (OSS)", () => {
  it("should link to the docs for static embedding", async () => {
    await setup();

    expect(
      screen.getAllByRole("link", { name: "Read the docs" })[0],
    ).toHaveAttribute(
      "href",
      "https://www.metabase.com/docs/latest/embedding/guest-embedding?utm_source=product&utm_medium=docs&utm_campaign=embedding&utm_content=embedding-homepage&source_plan=oss",
    );
  });

  it("should link to the docs for embed js embedding", async () => {
    await setup();

    const embedJsSection = screen.getByRole("region", {
      name: "Modular embedding",
    });

    // Then find the "Read the docs" button within that section
    const readEmbedJsDocsLink = within(embedJsSection).getByRole("link", {
      name: "Read the docs",
    });

    expect(readEmbedJsDocsLink).toHaveAttribute(
      "href",
      "https://www.metabase.com/docs/latest/embedding/modular-embedding?utm_source=product&utm_medium=docs&utm_campaign=embedding&utm_content=embedding-homepage&source_plan=oss",
    );
  });

  it("should link to the SDK quickstart", async () => {
    await setup();

    expect(
      screen.getAllByRole("link", { name: "Check out the Quickstart" })[0],
    ).toHaveAttribute(
      "href",
      "https://metaba.se/sdk-quick-start?utm_source=product&source_plan=oss&utm_content=embedding-homepage",
    );
  });

  it("should link to the SDK docs", async () => {
    await setup();

    const sdkSection = screen.getByRole("region", {
      name: "Embedded analytics SDK for React",
    });

    const readSdkDocsLink = within(sdkSection).getByRole("link", {
      name: "Read the docs",
    });

    expect(readSdkDocsLink).toHaveAttribute(
      "href",
      "https://metaba.se/sdk-docs?utm_source=product&source_plan=oss&utm_content=embedding-homepage",
    );
  });

  it("should link to the example dashboard if `example-dashboard-id` is set", async () => {
    await setup({ settings: { "example-dashboard-id": 1 } });

    expect(
      screen.getByRole("link", {
        name: /Embed an example dashboard/i,
      }),
    ).toHaveAttribute("href", "/dashboard/1");
  });

  it("should set 'embedding-homepage' to 'dismissed-done' when dismissing as done", async () => {
    await setup();
    await userEvent.hover(screen.getByText("Hide these"));

    await userEvent.click(screen.getByText("Embedding done, all good"));

    const lastCall = getLastHomepageSettingSettingCall();

    const body = await lastCall?.request?.json();
    expect(body).toEqual({ value: "dismissed-done" });
  });

  it("should set 'embedding-homepage' to 'dismissed-not-interested-now' when dismissing because not interested", async () => {
    await setup();
    await userEvent.hover(screen.getByText("Hide these"));

    await userEvent.click(screen.getByText("I'm not interested right now"));

    const lastCall = getLastHomepageSettingSettingCall();

    const body = await lastCall?.request?.json();
    expect(body).toEqual({ value: "dismissed-not-interested-now" });
  });

  it("should set 'embedding-homepage' to 'dismissed-run-into-issues' when dismissing because of issues", async () => {
    await setup();
    await userEvent.hover(screen.getByText("Hide these"));

    await userEvent.click(screen.getByText("I ran into issues"));

    const lastCall = getLastHomepageSettingSettingCall();

    const body = await lastCall?.request?.json();
    expect(body).toEqual({ value: "dismissed-run-into-issues" });
  });

  it("should show the advanced embeds upsell for OSS users", async () => {
    await setup({ isAdmin: true });

    expect(screen.getByText("More advanced embeds")).toBeInTheDocument();

    expect(
      screen.getByText(
        "Give your customers the full power of Metabase in your own app, with SSO, advanced permissions, customization, and more.",
      ),
    ).toBeInTheDocument();

    expect(
      screen.getByRole("link", { name: "Try Metabase Pro" }),
    ).toBeInTheDocument();

    expect(
      screen.getByRole("link", { name: "Try Metabase Pro" }),
    ).toHaveAttribute(
      "href",
      "https://store.staging.metabase.com/upgrade?utm_source=product&utm_medium=upsell&utm_campaign=advanced-embeds&utm_content=embedding-homepage&source_plan=oss&email=user%40metabase.test&first_name=Testy&last_name=Tableton&company=Metabae",
    );
  });
});
