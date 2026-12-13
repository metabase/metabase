import type { CollectionEssentials, IconName } from "metabase-types/api";

export type CollectionBreadcrumbCrumb = {
  kind: "collection";
  collection: CollectionEssentials;
  onClick?: () => void;
};

export type StaticBreadcrumbCrumb = {
  kind: "static";
  key: string;
  icon: IconName;
  label: string;
  to?: string;
  onClick?: () => void;
};

export type BreadcrumbCrumb = CollectionBreadcrumbCrumb | StaticBreadcrumbCrumb;
