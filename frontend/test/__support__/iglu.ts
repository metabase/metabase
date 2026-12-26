import { readFileSync } from "fs";
import { join } from "path";

import Ajv from "ajv";

const IGLU_URI_PATTERN =
  /^iglu:com\.metabase\/(?<name>[a-z_]+)\/jsonschema\/(?<version>\d+-\d+-\d+)$/;

/**
 * Loads the Metabase Iglu schema that a Snowplow self-describing event names
 * by URI. Throws for a URI that names no schema in the repository.
 */
export function loadIgluSchema(uri: string): object {
  const match = uri.match(IGLU_URI_PATTERN);
  if (!match?.groups) {
    throw new Error(`Not an Iglu schema URI of com.metabase: ${uri}`);
  }
  const { name, version } = match.groups;
  const schema: unknown = JSON.parse(
    readFileSync(
      join(
        __dirname,
        "../../..",
        "snowplow/iglu-client-embedded/schemas/com.metabase",
        name,
        "jsonschema",
        version,
      ),
      "utf-8",
    ),
  );
  if (typeof schema !== "object" || schema == null) {
    throw new Error(`Invalid schema: ${uri}`);
  }
  return schema;
}

/**
 * Tells whether the data of a self-describing event is valid against the Iglu
 * schema its URI names.
 */
export function isValidIgluEvent({
  schema,
  data,
}: {
  schema: string;
  data: unknown;
}): boolean {
  // Iglu schemas use their own meta-schema and keywords.
  const validate = new Ajv({ strict: false, validateSchema: false }).compile(
    loadIgluSchema(schema),
  );
  return validate(data);
}
