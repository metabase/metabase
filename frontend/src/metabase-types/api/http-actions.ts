/**
 * An HTTP action as its YAML file holds it, but its collection: what a data app's dev preview runs. The server checks
 * its definition.
 */
export type HttpActionFileAction = {
  entity_id?: string;
  name: string;
  description?: string | null;
  type: "http_action";
  http_action: Record<string, unknown>;
};

/** A run of an HTTP action without saving it, which a data app's dev preview sends for an admin. */
export type RunHttpActionDefinitionRequest = {
  action: HttpActionFileAction;
  parameters: HttpActionTestParameters;
};

/** How a data app's dev preview reads an HTTP action: an admin runs it from its file, and anyone else runs nothing. */
export type HttpActionPreview = { type: "run" } | { type: "skip" };

export type HttpActionTestParameters = Record<
  string,
  string | number | boolean | null
>;
