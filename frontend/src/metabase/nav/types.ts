import type { CollectionEssentials, IconName } from "metabase-types/api";

type CollectionBreadcrumbCrumb = {
  kind: "collection";
  collection: CollectionEssentials;
  onClick?: () => void;
};

type StaticBreadcrumbCrumb = {
  kind: "static";
  key: string;
  icon: IconName;
  label: string;
  to?: string;
  onClick?: () => void;
};

export type BreadcrumbCrumb = CollectionBreadcrumbCrumb | StaticBreadcrumbCrumb;

export type AddDataTab = "db" | "csv" | "gsheets";
