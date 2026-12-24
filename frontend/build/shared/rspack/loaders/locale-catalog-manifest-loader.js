// @ts-check

const { manifests } = require("../plugins/locale-catalogs");

/** @type {import('@rspack/core').LoaderDefinitionFunction} */
module.exports = function localeCatalogManifestLoader() {
  const manifest = manifests.get(this._compilation);
  if (!manifest) {
    throw new Error("Missing locale catalog manifest for this compilation");
  }

  const { basePrefix, filenames, localesDir, files, directoryExists } =
    manifest;
  if (directoryExists) {
    this.addContextDependency(localesDir);
  } else {
    this.addMissingDependency(localesDir);
  }
  for (const file of files) {
    this.addDependency(file);
  }

  return `import { createLocaleCatalogLoader } from "./locale-catalog-script-loader";
export const loadLocaleCatalog = createLocaleCatalogLoader(${JSON.stringify(filenames)}, ${JSON.stringify(basePrefix)});`;
};
