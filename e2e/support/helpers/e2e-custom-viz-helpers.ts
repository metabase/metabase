export const CUSTOM_VIZ_FIXTURE_TGZ =
  Cypress.config("projectRoot") +
  "/e2e/support/assets/example_custom_viz_plugin.tgz";

export const CUSTOM_VIZ_FIXTURE_TGZ_2 =
  Cypress.config("projectRoot") +
  "/e2e/support/assets/example_custom_viz_plugin_2.tgz";

export const CUSTOM_VIZ_FIXTURE_TGZ_3_SECURITY =
  Cypress.config("projectRoot") +
  "/e2e/support/assets/example_custom_viz_plugin_3_security.tgz";

export const CUSTOM_VIZ_FIXTURE_TGZ_4_SECURITY_COMPONENT =
  Cypress.config("projectRoot") +
  "/e2e/support/assets/example_custom_viz_plugin_4_security_component.tgz";

// Identifier comes from the manifest's `name` field in the packaged bundle.
export const CUSTOM_VIZ_IDENTIFIER = "demo-viz";

export const CUSTOM_VIZ_IDENTIFIER_2 = "demo-viz-2";

export const CUSTOM_VIZ_IDENTIFIER_3_SECURITY = "demo-viz-security";

export const CUSTOM_VIZ_IDENTIFIER_4_SECURITY_COMPONENT =
  "demo-viz-security-component";

// Frontend display type: "custom:{identifier}"
export const CUSTOM_VIZ_DISPLAY = `custom:${CUSTOM_VIZ_IDENTIFIER}` as const;

// -- Intercept helpers --

export function interceptPluginBundle() {
  cy.intercept("GET", "/api/ee/custom-viz-plugin/*/bundle*").as("pluginBundle");
}

export function interceptPluginList() {
  cy.intercept("GET", "/api/ee/custom-viz-plugin/list").as("pluginList");
}

export function interceptPluginCreate() {
  cy.intercept("POST", "/api/ee/custom-viz-plugin").as("pluginCreate");
}

export function interceptPluginRefresh() {
  cy.intercept("POST", "/api/ee/custom-viz-plugin/*/refresh").as(
    "pluginRefresh",
  );
}

export function waitForPluginBundle() {
  return cy.wait("@pluginBundle");
}

// -- Navigation helpers --

export function visitCustomVizSettings() {
  cy.visit("/admin/settings/custom-visualizations");
}

export function visitCustomVizNewForm() {
  cy.visit("/admin/settings/custom-visualizations/new");
}

export function visitCustomVizDevelopment() {
  cy.visit("/admin/settings/custom-visualizations/development");
}

// -- UI helpers --

export function getAddVisualizationLink() {
  return cy.findByRole("link", { name: /Add$/ });
}

/**
 * Drop a .tgz onto the custom-viz bundle dropzone.
 * Accepts a fixture path (string) or a Cypress FileReference for inline buffers.
 */
export function dropCustomVizBundle(
  file: Parameters<Cypress.Chainable["selectFile"]>[0],
) {
  return cy.get('input[type="file"]').selectFile(file, { force: true });
}
