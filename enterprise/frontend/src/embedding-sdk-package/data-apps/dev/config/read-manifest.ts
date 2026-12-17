/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import fs from "node:fs";
import path from "node:path";

import { load as parseYaml } from "js-yaml";

export type DataAppManifest = {
  slug?: string;
  allowed_hosts?: string[];
  /** The entity ID of the app's collection, whose file sits under the repository's `collections/data_apps/`. */
  collection?: string;
  /** The entity IDs of the actions the app runs besides its own, from its `allowed_actions` entries. */
  allowed_actions?: string[];
};

const isString = (value: unknown): value is string => typeof value === "string";

const parseCollection = (
  value: unknown,
  manifestPath: string,
): string | undefined => {
  if (value == null) {
    return undefined;
  }

  if (!isString(value)) {
    throw new Error(`${manifestPath}: "collection" must be an entity ID.`);
  }

  return value;
};

const parseAllowedActions = (
  value: unknown,
  manifestPath: string,
): string[] | undefined => {
  if (value == null) {
    return undefined;
  }

  const actionIds = Array.isArray(value)
    ? value.map((entry: unknown) =>
        typeof entry === "object" &&
        entry !== null &&
        "action_id" in entry &&
        isString(entry.action_id)
          ? entry.action_id
          : undefined,
      )
    : [];

  if (!Array.isArray(value) || !actionIds.every(isString)) {
    throw new Error(
      `${manifestPath}: "allowed_actions" must be a list of {action_id} entries.`,
    );
  }

  return actionIds;
};

const parseAllowedHosts = (
  value: unknown,
  manifestPath: string,
): string[] | undefined => {
  if (value == null) {
    return undefined;
  }

  if (!Array.isArray(value)) {
    throw new Error(`${manifestPath}: "allowed_hosts" must be a list.`);
  }

  if (!value.every(isString)) {
    const nonString = value.find((host) => !isString(host));

    throw new Error(
      `${manifestPath}: every "allowed_hosts" entry must be a string, got ${JSON.stringify(
        nonString,
      )}.`,
    );
  }

  return value;
};

const parseSlug = (
  value: unknown,
  manifestPath: string,
): string | undefined => {
  if (value == null) {
    return undefined;
  }

  if (!isString(value)) {
    throw new Error(`${manifestPath}: "slug" must be a string.`);
  }

  return value;
};

/** Throws an error that names `file` when `contents` is not valid YAML. */
export const parseYamlFile = (file: string, contents: string): unknown => {
  try {
    return parseYaml(contents);
  } catch (error) {
    throw new Error(
      `Could not parse ${file}: ${
        error instanceof Error ? error.message : String(error)
      }`,
    );
  }
};

export const readManifest = (
  appRoot: string,
): { manifestPath: string; manifest: DataAppManifest } | null => {
  const manifestPath = [path.join(appRoot, "data_app.yaml")].find((candidate) =>
    fs.existsSync(candidate),
  );

  if (!manifestPath) {
    return null;
  }

  const parsed = parseYamlFile(
    manifestPath,
    fs.readFileSync(manifestPath, "utf8"),
  );

  const raw: {
    slug?: unknown;
    allowed_hosts?: unknown;
    collection?: unknown;
    allowed_actions?: unknown;
  } = typeof parsed === "object" && parsed !== null ? parsed : {};

  return {
    manifestPath,
    manifest: {
      slug: parseSlug(raw.slug, manifestPath),
      allowed_hosts: parseAllowedHosts(raw.allowed_hosts, manifestPath),
      collection: parseCollection(raw.collection, manifestPath),
      allowed_actions: parseAllowedActions(raw.allowed_actions, manifestPath),
    },
  };
};
