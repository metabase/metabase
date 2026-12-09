import { match } from "ts-pattern";
import { c, msgid, ngettext, t } from "ttag";

import { getCollectionLocationUrl } from "metabase/common/collections/urls";
import {
  getCollectionPathAsArray,
  isDataAppCollection,
  isLibraryRootOrSubCollection,
  isRootCollection,
} from "metabase/common/collections/utils";
import type { CollectionTypeInfo } from "metabase/plugins/oss/library";
import * as Urls from "metabase/urls";
import type { NamedUser } from "metabase/utils/user";
import { visualizations } from "metabase/viz-core";
import {
  HTTP_ACTION_ICON_NAME,
  HTTP_SERVICE_ICON_NAME,
} from "metabase-enterprise/http-actions/utils";
import { getParameterType } from "metabase-lib/v1/parameters/utils/parameter-type";
import type {
  ActionDependencyNodeData,
  AnalysisFindingError,
  AnalysisFindingErrorType,
  CardDependencyNodeData,
  CardId,
  CardType,
  Collection,
  DatasetColumn,
  DependencyEntry,
  DependencyGroupType,
  DependencyId,
  DependencyNode,
  DependencyType,
  Field,
  IconName,
  MeasureId,
  Parameter,
  SegmentId,
  SourceReplacementEntry,
  Table,
  Transform,
  VisualizationDisplay,
} from "metabase-types/api";
import { isHttpActionType } from "metabase-types/guards";

import type {
  DependencyError,
  DependencyErrorGroup,
  DependencyErrorInfo,
  DependencyFilterOptions,
  DependencyGroupTypeInfo,
  DependentGroup,
  NodeId,
  NodeLink,
  NodeLocationInfo,
} from "./types";

export function isSameNode(
  entry1: DependencyEntry,
  entry2: DependencyEntry,
): boolean {
  return entry1.id === entry2.id && entry1.type === entry2.type;
}

export function getNodeId(
  id: DependencyId | string,
  type: DependencyType | string,
): NodeId {
  return `${id}-${type}`;
}

export function getNodeLabel(node: DependencyNode): string {
  switch (node.type) {
    case "table":
      return node.data.display_name;
    case "sandbox":
      return node.data.table?.display_name ?? t`Row and column security rule`;
    default:
      return node.data.name;
  }
}

export function getNodeDescription(node: DependencyNode): string | null {
  switch (node.type) {
    case "document":
    case "sandbox":
    case "test-fixture":
    case "http-action-secret":
    case "http-action-variable":
    case "http-action-service":
      return null;
    default:
      return node.data.description ?? "";
  }
}

export function getNodeIcon(node: DependencyNode): IconName {
  if (node.type === "action" && isHttpActionType(node.data.type)) {
    return HTTP_ACTION_ICON_NAME;
  }
  return getNodeIconWithType(
    node.type,
    node.type === "card" ? node.data.type : undefined,
    node.type === "card" ? node.data.display : undefined,
    node.type === "card" ? node.data.query_type : undefined,
  );
}

export function getNodeIconWithType(
  type: DependencyType,
  cardType?: CardType,
  cardDisplay?: VisualizationDisplay,
  queryType?: "native" | "query",
): IconName {
  switch (type) {
    case "card":
      switch (cardType) {
        case "question":
          if (queryType === "native") {
            return "sql";
          }
          return cardDisplay != null
            ? (visualizations.get(cardDisplay)?.iconName ?? "table2")
            : "table2";
        case "model":
          return "model";
        case "metric":
          return "metric";
        default:
          return "table2";
      }
    case "table":
      return "table";
    case "transform":
      return "transform";
    case "snippet":
      return "snippet";
    case "dashboard":
      return "dashboard";
    case "document":
      return "document";
    case "sandbox":
      return "permissions_limited";
    case "segment":
      return "segment";
    case "measure":
      return "ruler";
    case "action":
      return "bolt";
    case "data-app":
      return "app";
    case "transform-test":
    case "card-test":
    case "segment-test":
    case "measure-test":
    case "action-test":
      return "test_tube";
    case "test-fixture":
      return "table2";
    case "http-action-secret":
      return "lock";
    case "http-action-variable":
      return "variable";
    case "http-action-service":
      return HTTP_SERVICE_ICON_NAME;
  }
}

function getCardLinkLabel(cardType: CardType): string {
  switch (cardType) {
    case "question":
      return t`View this question`;
    case "model":
      return t`View this model`;
    case "metric":
      return t`View this metric`;
  }
}

function isInDataAppCollection(
  collection: Pick<Collection, "namespace"> | null | undefined,
) {
  return (
    collection !== null &&
    collection !== undefined &&
    isDataAppCollection(collection)
  );
}

function getCardLinkUrl(
  id: CardId,
  {
    name,
    type,
    collection,
  }: Pick<CardDependencyNodeData, "name" | "type"> & {
    collection?: CollectionTypeInfo | null;
  },
): string {
  const isLibraryMetric =
    type === "metric" &&
    collection != null &&
    isLibraryRootOrSubCollection(collection);
  return isLibraryMetric
    ? Urls.dataStudioMetric(id)
    : Urls.card({ id, name, type });
}

type TableLocation = Pick<Table, "id" | "db_id" | "schema">;

function getSegmentUrl(
  segmentId: SegmentId,
  table: TableLocation | null | undefined,
): string | null {
  return table != null
    ? Urls.dataStudioDataModelSegment({
        databaseId: table.db_id,
        schemaName: table.schema,
        tableId: table.id,
        segmentId,
      })
    : null;
}

function getMeasureUrl(
  measureId: MeasureId,
  table: TableLocation | null | undefined,
): string | null {
  return table != null
    ? Urls.dataStudioDataModelMeasure({
        databaseId: table.db_id,
        schemaName: table.schema,
        tableId: table.id,
        measureId,
      })
    : null;
}

export function getNodeLink(node: DependencyNode): NodeLink | null {
  switch (node.type) {
    case "card":
      if (isInDataAppCollection(node.data.collection)) {
        return null;
      }
      return {
        label: getCardLinkLabel(node.data.type),
        url: getCardLinkUrl(node.id, node.data),
      };
    case "table":
      return {
        label: t`View metadata`,
        url: Urls.dataStudioData({
          databaseId: node.data.db_id,
          schemaName: node.data.schema,
          tableId: node.id,
        }),
      };
    case "transform":
      return {
        label: t`View this transform`,
        url: Urls.transform(node.id),
      };
    case "dashboard":
      return {
        label: t`View this dashboard`,
        url: Urls.dashboard({ id: node.id, name: node.data.name }),
      };
    case "document":
      return {
        label: t`View this document`,
        url: Urls.document({ id: node.id }),
      };
    case "sandbox":
      if (node.data.table != null) {
        return {
          label: t`View this permission`,
          url: Urls.tableDataPermissions(
            node.data.table.db_id,
            node.data.table.schema,
            node.data.table.id,
          ),
        };
      }
      return null;
    case "segment": {
      const url = getSegmentUrl(node.id, node.data.table);
      return url != null ? { label: t`View this segment`, url } : null;
    }
    case "measure": {
      const url = getMeasureUrl(node.id, node.data.table);
      return url != null ? { label: t`View this measure`, url } : null;
    }
    case "snippet":
      return {
        label: t`View this SQL snippet`,
        url: Urls.dataStudioSnippet(node.id),
      };
    case "action":
      return node.data.model_id == null &&
        !isInDataAppCollection(node.data.collection)
        ? { label: t`View this action`, url: Urls.dataStudioAction(node.id) }
        : null;
    case "data-app":
      return {
        label: t`View this data app`,
        url: Urls.dataApp(node.data.slug),
      };
    case "transform-test":
      return {
        label: t`View this test`,
        url: Urls.transformTest(node.data.transform_id, node.id),
      };
    case "card-test":
      return node.data.card?.type === "metric"
        ? {
            label: t`View this test`,
            url: Urls.dataStudioMetricTest(node.data.card_id, node.id),
          }
        : null;
    case "segment-test": {
      const url = getSegmentUrl(node.data.segment_id, node.data.segment?.table);
      return url != null
        ? { label: t`View this test`, url: Urls.dataTest(url, node.id) }
        : null;
    }
    case "action-test":
      return node.data.action != null &&
        node.data.action.model_id == null &&
        !isInDataAppCollection(node.data.action.collection)
        ? {
            label: t`View this test`,
            url: Urls.dataStudioActionTest(node.data.action_id, node.id),
          }
        : null;
    case "measure-test": {
      const url = getMeasureUrl(node.data.measure_id, node.data.measure?.table);
      return url != null
        ? { label: t`View this test`, url: Urls.dataTest(url, node.id) }
        : null;
    }
    case "test-fixture":
      return null;
    case "http-action-secret":
      // a secret whose service is gone has no page
      return node.data.service_id === null
        ? null
        : {
            label: t`View this secret`,
            url: Urls.dataStudioServiceValue(
              node.data.service_id,
              "secrets",
              node.id,
            ),
          };
    case "http-action-variable":
      return node.data.service_id === null
        ? null
        : {
            label: t`View this variable`,
            url: Urls.dataStudioServiceValue(
              node.data.service_id,
              "variables",
              node.id,
            ),
          };
    case "http-action-service":
      return {
        label: t`View this service`,
        url: Urls.dataStudioService(node.id),
      };
  }
}

export function getNodeLocationInfo(
  node: DependencyNode,
): NodeLocationInfo | null {
  switch (node.type) {
    case "card":
      if (node.data.dashboard != null) {
        return {
          icon: "dashboard",
          links: [
            {
              label: node.data.dashboard.name,
              url: Urls.dashboard(node.data.dashboard),
            },
          ],
        };
      }
      if (node.data.document != null) {
        return {
          icon: "document",
          links: [
            {
              label: node.data.document.name,
              url: Urls.document(node.data.document),
            },
          ],
        };
      }
      if (node.data.collection != null) {
        return {
          icon: "collection",
          links: [
            {
              label: node.data.collection.name,
              url: getCollectionLocationUrl(node.data.collection),
            },
          ],
        };
      }
      return null;
    case "table":
      if (node.data.db != null) {
        return {
          icon: "database",
          links: [
            {
              label: node.data.db.name,
              url: Urls.dataStudioData({ databaseId: node.data.db_id }),
            },
            ...(node.data.schema
              ? [
                  {
                    label: node.data.schema,
                    url: Urls.dataStudioData({
                      databaseId: node.data.db_id,
                      schemaName: node.data.schema,
                    }),
                  },
                ]
              : []),
          ],
        };
      }
      return null;
    case "dashboard":
    case "document":
      if (node.data.collection != null) {
        return {
          icon: "collection",
          links: [
            {
              label: node.data.collection.name,
              url: Urls.collection(node.data.collection),
            },
          ],
        };
      }
      return null;
    case "segment":
      if (node.data.table != null) {
        return {
          icon: "table",
          links: [
            {
              label: node.data.table.display_name,
              url: Urls.dataStudioData({
                databaseId: node.data.table.db_id,
                schemaName: node.data.table.schema,
                tableId: node.data.table.id,
                tab: "segments",
              }),
            },
          ],
        };
      }
      return null;
    case "measure":
      if (node.data.table != null) {
        return {
          icon: "table",
          links: [
            {
              label: node.data.table.display_name,
              url: Urls.dataStudioData({
                databaseId: node.data.table.db_id,
                schemaName: node.data.table.schema,
                tableId: node.data.table.id,
                tab: "measures",
              }),
            },
          ],
        };
      }
      return null;
    case "snippet":
      if (node.data.collection != null) {
        return {
          icon: "collection",
          links: [
            {
              label: node.data.collection.name,
              url: Urls.dataStudioSnippets(),
            },
          ],
        };
      }
      return null;
    case "action":
      return isDataStudioAction(node.data)
        ? getDataActionLocationInfo(node.data.collection)
        : null;
    case "transform-test":
      return node.data.transform != null
        ? {
            icon: "transform",
            links: [
              {
                label: node.data.transform.name,
                url: Urls.transform(node.data.transform.id),
              },
            ],
          }
        : null;
    case "card-test": {
      const card = node.data.card;
      return card != null && !isInDataAppCollection(card.collection)
        ? {
            icon: getNodeIconWithType("card", card.type),
            links: [{ label: card.name, url: getCardLinkUrl(card.id, card) }],
          }
        : null;
    }
    case "segment-test": {
      const segment = node.data.segment;
      const url = segment && getSegmentUrl(segment.id, segment.table);
      return segment != null && url != null
        ? { icon: "segment", links: [{ label: segment.name, url }] }
        : null;
    }
    case "action-test":
      return node.data.action != null &&
        node.data.action.model_id == null &&
        !isInDataAppCollection(node.data.action.collection)
        ? {
            icon: "bolt",
            links: [
              {
                label: node.data.action.name,
                url: Urls.dataStudioAction(node.data.action.id),
              },
            ],
          }
        : null;
    case "measure-test": {
      const measure = node.data.measure;
      const url = measure && getMeasureUrl(measure.id, measure.table);
      return measure != null && url != null
        ? { icon: "ruler", links: [{ label: measure.name, url }] }
        : null;
    }
    case "transform":
    case "sandbox":
    case "data-app":
    case "test-fixture":
    case "http-action-secret":
    case "http-action-variable":
    case "http-action-service":
      return null;
  }
}

export function isDataStudioAction({
  model_id,
  collection,
}: Pick<ActionDependencyNodeData, "model_id" | "collection">): boolean {
  return (
    model_id == null &&
    (collection == null ||
      isRootCollection(collection) ||
      collection.namespace === "data-actions")
  );
}

function getDataActionLocationInfo(
  collection: Collection | null | undefined,
): NodeLocationInfo {
  if (collection != null && !isRootCollection(collection)) {
    return {
      icon: "collection",
      links: [
        {
          label: collection.name,
          url: Urls.dataStudioActions({
            expandedIds: getCollectionPathAsArray(collection),
          }),
        },
      ],
    };
  }
  return {
    icon: "collection",
    links: [{ label: t`Data actions`, url: Urls.dataStudioActions() }],
  };
}

export function getNodeOwner(node: DependencyNode): NamedUser | null {
  switch (node.type) {
    case "table":
    case "transform":
      return node.data.owner ?? null;
    default:
      return null;
  }
}

export function canNodeHaveOwner(type: DependencyType): boolean {
  switch (type) {
    case "table":
    case "transform":
      return true;
    default:
      return false;
  }
}

export function getNodeCreatedAt(node: DependencyNode): string | null {
  switch (node.type) {
    case "card":
    case "dashboard":
    case "document":
    case "segment":
    case "measure":
    case "snippet":
    case "transform":
    case "action":
    case "transform-test":
    case "card-test":
    case "segment-test":
    case "measure-test":
    case "action-test":
    case "test-fixture":
    case "http-action-secret":
    case "http-action-variable":
    case "http-action-service":
      return node.data.created_at;
    case "data-app":
      return node.data.created_at ?? null;
    default:
      return null;
  }
}

export function getNodeCreatedBy(node: DependencyNode): NamedUser | null {
  switch (node.type) {
    case "card":
    case "dashboard":
    case "document":
    case "segment":
    case "measure":
    case "snippet":
    case "transform":
    case "action":
    case "transform-test":
    case "card-test":
    case "segment-test":
    case "measure-test":
    case "action-test":
    case "test-fixture":
      return node.data.creator ?? null;
    default:
      return null;
  }
}

export function getNodeLastEditedAt(node: DependencyNode): string | null {
  switch (node.type) {
    case "card":
    case "dashboard":
      return node.data["last-edit-info"]?.timestamp ?? null;
    default:
      return null;
  }
}

export function getNodeLastEditedBy(node: DependencyNode): NamedUser | null {
  switch (node.type) {
    case "card":
    case "dashboard":
      return node.data["last-edit-info"] ?? null;
    default:
      return null;
  }
}

export function canNodeHaveViewCount(type: DependencyType): boolean {
  switch (type) {
    case "card":
    case "dashboard":
    case "document":
      return true;
    default:
      return false;
  }
}

export function getNodeViewCount(node: DependencyNode): number | null {
  switch (node.type) {
    case "card":
    case "dashboard":
    case "document":
      return node.data.view_count ?? 0;
    default:
      return null;
  }
}

export function getNodeViewCountLabel(viewCount: number): string {
  return ngettext(msgid`${viewCount} view`, `${viewCount} views`, viewCount);
}

export function getNodeTransform(node: DependencyNode): Transform | null {
  if (node.type === "table") {
    return node.data.transform ?? null;
  }
  return null;
}

export type DependencyNodeField = Field | DatasetColumn;

export function getNodeFields(
  node: DependencyNode,
): DependencyNodeField[] | null {
  switch (node.type) {
    case "card":
      return node.data.result_metadata ?? [];
    case "table":
      return node.data.fields ?? [];
    case "sandbox":
      return node.data.table?.fields ?? [];
    case "transform":
    case "snippet":
    case "dashboard":
    case "document":
    case "segment":
    case "measure":
    case "action":
      return null;
    default:
      return null;
  }
}

export function getNodeParameters(node: DependencyNode): Parameter[] | null {
  return node.type === "action" && node.data.model_id == null
    ? (node.data.parameters ?? [])
    : null;
}

export function getParameterIcon(parameter: Parameter): IconName {
  switch (getParameterType(parameter)) {
    case "id":
      return "label";
    case "number":
      return "int";
    case "date":
    case "temporal-unit":
      return "calendar";
    case "boolean":
      return "io";
    case "location":
      return "location";
    default:
      return "string";
  }
}

export function getNodeFieldsLabel(fieldCount = 0) {
  return fieldCount === 1 ? t`Field` : t`Fields`;
}

export function getNodeFieldsLabelWithCount(fieldCount: number) {
  return ngettext(
    msgid`${fieldCount} field`,
    `${fieldCount} fields`,
    fieldCount,
  );
}

export function getNodeSourceReplacementEntry(
  node: DependencyNode,
): SourceReplacementEntry | null {
  switch (node.type) {
    case "table":
      return { id: node.id, type: node.type };
    case "card":
      if (isInDataAppCollection(node.data.collection)) {
        return null;
      }
      if (node.data.type === "question" || node.data.type === "model") {
        return { id: node.id, type: node.type };
      }
      return null;
    default:
      return null;
  }
}

export function getCardType(groupType: DependencyGroupType): CardType | null {
  switch (groupType) {
    case "question":
    case "model":
    case "metric":
      return groupType;
    case "question-test":
      return "question";
    case "model-test":
      return "model";
    case "metric-test":
      return "metric";
    default:
      return null;
  }
}

export function getDependencyType(
  groupType: DependencyGroupType,
): DependencyType {
  switch (groupType) {
    case "question":
    case "model":
    case "metric":
      return "card";
    case "question-test":
    case "model-test":
    case "metric-test":
      return "card-test";
    default:
      return groupType;
  }
}

export function getDependencyGroupType(
  node: DependencyNode,
): DependencyGroupType {
  switch (node.type) {
    case "card":
      return node.data.type;
    case "table":
      return "table";
    case "transform":
      return "transform";
    case "dashboard":
      return "dashboard";
    case "document":
      return "document";
    case "sandbox":
      return "sandbox";
    case "segment":
      return "segment";
    case "measure":
      return "measure";
    case "snippet":
      return "snippet";
    case "action":
      return "action";
    case "data-app":
      return "data-app";
    case "card-test":
      return getCardTestGroupType(node.data.card?.type);
    case "transform-test":
    case "segment-test":
    case "measure-test":
    case "action-test":
    case "test-fixture":
      return node.type;
    case "http-action-secret":
      return "http-action-secret";
    case "http-action-variable":
      return "http-action-variable";
    case "http-action-service":
      return "http-action-service";
  }
}

function getCardTestGroupType(
  cardType: CardType | undefined,
): DependencyGroupType {
  return match(cardType)
    .with("model", () => "model-test" as const)
    .with("metric", () => "metric-test" as const)
    .with("question", undefined, () => "question-test" as const)
    .exhaustive();
}

export function getDependencyGroupTypeInfo(
  groupType: DependencyGroupType,
): DependencyGroupTypeInfo {
  switch (groupType) {
    case "question":
      return { label: t`Question`, color: "text-secondary" };
    case "model":
      return { label: t`Model`, color: "core-brand" };
    case "metric":
      return { label: t`Metric`, color: "core-summarize" };
    case "table":
      return { label: t`Table`, color: "core-brand" };
    case "transform":
      return { label: t`Transform`, color: "feedback-warning" };
    case "snippet":
      return { label: t`SQL snippet`, color: "text-secondary" };
    case "dashboard":
      return { label: t`Dashboard`, color: "core-filter" };
    case "document":
      return { label: t`Document`, color: "text-secondary" };
    case "sandbox":
      return {
        label: t`Row and column security rule`,
        color: "feedback-negative",
      };
    case "segment":
      return { label: t`Segment`, color: "accent2" };
    case "measure":
      return { label: t`Measure`, color: "core-summarize" };
    case "action":
      return { label: t`Data action`, color: "text-secondary" };
    case "data-app":
      return { label: t`Data app`, color: "accent4" };
    case "transform-test":
      return { label: t`Transform test`, color: "text-secondary" };
    case "question-test":
      return { label: t`Question test`, color: "text-secondary" };
    case "model-test":
      return { label: t`Model test`, color: "text-secondary" };
    case "metric-test":
      return { label: t`Metric test`, color: "text-secondary" };
    case "segment-test":
      return { label: t`Segment test`, color: "text-secondary" };
    case "measure-test":
      return { label: t`Measure test`, color: "text-secondary" };
    case "action-test":
      return { label: t`Data action test`, color: "text-secondary" };
    case "test-fixture":
      return { label: t`Test fixture`, color: "text-secondary" };
    case "http-action-secret":
      return { label: t`Secret`, color: "text-secondary" };
    case "http-action-variable":
      return { label: t`Variable`, color: "text-secondary" };
    case "http-action-service":
      return { label: t`Service`, color: "text-secondary" };
  }
}

export function getDependencyGroupIcon(groupType: DependencyGroupType) {
  const type = getDependencyType(groupType);
  const cardType = getCardType(groupType);

  return getNodeIconWithType(type, cardType ?? undefined);
}

export function getNodeTypeInfo(node: DependencyNode): DependencyGroupTypeInfo {
  // For SQL questions, return a special label
  if (
    node.type === "card" &&
    node.data.type === "question" &&
    node.data.query_type === "native"
  ) {
    return { label: t`SQL question`, color: "text-secondary" };
  }

  if (node.type === "action" && isHttpActionType(node.data.type)) {
    return { label: t`HTTP action`, color: "text-secondary" };
  }

  // For all other cases, use the standard group type info
  return getDependencyGroupTypeInfo(getDependencyGroupType(node));
}

export function getDependencyTypes(
  groupTypes: DependencyGroupType[],
): DependencyType[] {
  const types = groupTypes.map(getDependencyType);
  return Array.from(new Set(types));
}

function getCardTypesOf(
  groupTypes: DependencyGroupType[],
  type: "card" | "card-test",
): CardType[] {
  const cardTypes = groupTypes
    .filter((groupType) => getDependencyType(groupType) === type)
    .map(getCardType)
    .filter((cardType) => cardType !== null);
  return Array.from(new Set(cardTypes));
}

export function getCardTypes(groupTypes: DependencyGroupType[]): CardType[] {
  return getCardTypesOf(groupTypes, "card");
}

export function getCardTestTypes(
  groupTypes: DependencyGroupType[],
): CardType[] {
  return getCardTypesOf(groupTypes, "card-test");
}

export function getDependentGroups(node: DependencyNode): DependentGroup[] {
  const {
    question = 0,
    model = 0,
    metric = 0,
    table = 0,
    transform = 0,
    snippet = 0,
    dashboard = 0,
    document = 0,
    sandbox = 0,
    segment = 0,
    measure = 0,
    action = 0,
    "data-app": dataApp = 0,
    "transform-test": transformTest = 0,
    "question-test": questionTest = 0,
    "model-test": modelTest = 0,
    "metric-test": metricTest = 0,
    "segment-test": segmentTest = 0,
    "measure-test": measureTest = 0,
    "action-test": actionTest = 0,
    "test-fixture": testFixture = 0,
    "http-action-service": service = 0,
  } = node.dependents_count ?? {};

  const groups: DependentGroup[] = [
    { type: "question", count: question },
    { type: "model", count: model },
    { type: "metric", count: metric },
    { type: "table", count: table },
    { type: "transform", count: transform },
    { type: "snippet", count: snippet },
    { type: "dashboard", count: dashboard },
    { type: "document", count: document },
    { type: "sandbox", count: sandbox },
    { type: "segment", count: segment },
    { type: "measure", count: measure },
    { type: "action", count: action },
    { type: "data-app", count: dataApp },
    { type: "transform-test", count: transformTest },
    { type: "question-test", count: questionTest },
    { type: "model-test", count: modelTest },
    { type: "metric-test", count: metricTest },
    { type: "segment-test", count: segmentTest },
    { type: "measure-test", count: measureTest },
    { type: "action-test", count: actionTest },
    { type: "test-fixture", count: testFixture },
    { type: "http-action-service", count: service },
  ];

  return groups.filter(({ count }) => count !== 0);
}

export function getDependentsCount(node: DependencyNode): number {
  if (node.dependents_count == null) {
    return 0;
  }
  return Object.values(node.dependents_count).reduce(
    (total, count) => total + count,
    0,
  );
}

export function getDependencyGroupTitle(
  node: DependencyNode,
  groups: DependentGroup[],
) {
  if (node.type === "sandbox") {
    return t`Restricts table data`;
  }
  if (groups.length === 0) {
    return t`Nothing uses this`;
  }
  if (node.type === "transform") {
    return t`Generates`;
  }
  return t`Used by`;
}

/** Whether the actions that use a node of `nodeType` are HTTP actions: those of a secret, a variable or a service. */
export function areActionDependentsHttpActions(
  nodeType: DependencyType,
): boolean {
  return (
    nodeType === "http-action-secret" ||
    nodeType === "http-action-variable" ||
    nodeType === "http-action-service"
  );
}

/** The count of `group`, the dependents of a node of `nodeType`. */
export function getDependentGroupLabel(
  { type, count }: DependentGroup,
  nodeType: DependencyType,
): string {
  switch (type) {
    case "question":
      return ngettext(msgid`${count} question`, `${count} questions`, count);
    case "model":
      return ngettext(msgid`${count} model`, `${count} models`, count);
    case "metric":
      return ngettext(msgid`${count} metric`, `${count} metrics`, count);
    case "table":
      return ngettext(msgid`${count} table`, `${count} tables`, count);
    case "transform":
      return ngettext(msgid`${count} transform`, `${count} transforms`, count);
    case "snippet":
      return ngettext(
        msgid`${count} SQL snippet`,
        `${count} SQL snippets`,
        count,
      );
    case "dashboard":
      return ngettext(msgid`${count} dashboard`, `${count} dashboards`, count);
    case "document":
      return ngettext(msgid`${count} document`, `${count} documents`, count);
    case "sandbox":
      return ngettext(
        msgid`${count} row and column security rule`,
        `${count} row and column security rules`,
        count,
      );
    case "segment":
      return c("{0} is the number of segments").ngettext(
        msgid`${count} segment`,
        `${count} segments`,
        count,
      );
    case "measure":
      return c("{0} is the number of measures").ngettext(
        msgid`${count} measure`,
        `${count} measures`,
        count,
      );
    case "action":
      return areActionDependentsHttpActions(nodeType)
        ? c("{0} is the number of HTTP actions").ngettext(
            msgid`${count} HTTP action`,
            `${count} HTTP actions`,
            count,
          )
        : c("{0} is the number of data actions").ngettext(
            msgid`${count} data action`,
            `${count} data actions`,
            count,
          );
    case "data-app":
      return c("{0} is the number of data apps").ngettext(
        msgid`${count} data app`,
        `${count} data apps`,
        count,
      );
    case "transform-test":
      return c("{0} is the number of tests").ngettext(
        msgid`${count} transform test`,
        `${count} transform tests`,
        count,
      );
    case "question-test":
      return c("{0} is the number of tests").ngettext(
        msgid`${count} question test`,
        `${count} question tests`,
        count,
      );
    case "model-test":
      return c("{0} is the number of tests").ngettext(
        msgid`${count} model test`,
        `${count} model tests`,
        count,
      );
    case "metric-test":
      return c("{0} is the number of tests").ngettext(
        msgid`${count} metric test`,
        `${count} metric tests`,
        count,
      );
    case "segment-test":
      return c("{0} is the number of tests").ngettext(
        msgid`${count} segment test`,
        `${count} segment tests`,
        count,
      );
    case "measure-test":
      return c("{0} is the number of tests").ngettext(
        msgid`${count} measure test`,
        `${count} measure tests`,
        count,
      );
    case "action-test":
      return c("{0} is the number of tests").ngettext(
        msgid`${count} data action test`,
        `${count} data action tests`,
        count,
      );
    case "test-fixture":
      return c("{0} is the number of test fixtures").ngettext(
        msgid`${count} test fixture`,
        `${count} test fixtures`,
        count,
      );
    case "http-action-service":
      return c("{0} is the number of services").ngettext(
        msgid`${count} service`,
        `${count} services`,
        count,
      );
    default:
      return ngettext(msgid`${count} entity`, `${count} entities`, count);
  }
}

function areGroupTypesEqual(
  groupTypes1: DependencyGroupType[],
  groupTypes2: DependencyGroupType[],
): boolean {
  const groupTypes1Set = new Set(groupTypes1);
  return (
    groupTypes1Set.size === groupTypes2.length &&
    groupTypes2.every((groupType) => groupTypes1Set.has(groupType))
  );
}

export function areFilterOptionsEqual(
  filterOptions1: DependencyFilterOptions,
  filterOptions2: DependencyFilterOptions,
): boolean {
  return (
    areGroupTypesEqual(filterOptions1.groupTypes, filterOptions2.groupTypes) &&
    filterOptions1.includePersonalCollections ===
      filterOptions2.includePersonalCollections
  );
}

export function getErrorTypeLabel(
  type: AnalysisFindingErrorType,
  count = 0,
): string {
  switch (type) {
    case "missing-table":
      return count === 1 ? t`Missing table` : t`Missing tables`;
    case "missing-card":
      return count === 1 ? t`Missing question` : t`Missing questions`;
    case "missing-column":
      return count === 1 ? t`Missing column` : t`Missing columns`;
    case "missing-table-alias":
      return count === 1 ? t`Missing table alias` : t`Missing table aliases`;
    case "duplicate-column":
      return count === 1 ? t`Duplicate column` : t`Duplicate columns`;
    case "syntax-error":
      return count === 1 ? t`Syntax error` : t`Syntax errors`;
    case "validation-exception-error":
      return count === 1 ? t`Unknown problem` : t`Unknown problems`;
    case "test-refusal":
      return count === 1 ? t`Test can't run` : t`Tests can't run`;
  }
}

export function getErrorTypeLabelWithCount(
  type: AnalysisFindingErrorType,
  count = 0,
): string {
  switch (type) {
    case "missing-table":
      return ngettext(
        msgid`${count} missing table`,
        `${count} missing tables`,
        count,
      );
    case "missing-card":
      return ngettext(
        msgid`${count} missing question`,
        `${count} missing questions`,
        count,
      );
    case "missing-column":
      return ngettext(
        msgid`${count} missing column`,
        `${count} missing columns`,
        count,
      );
    case "missing-table-alias":
      return ngettext(
        msgid`${count} missing table alias`,
        `${count} missing table aliases`,
        count,
      );
    case "duplicate-column":
      return ngettext(
        msgid`${count} duplicate column`,
        `${count} duplicate columns`,
        count,
      );
    case "syntax-error":
      return ngettext(
        msgid`${count} syntax error`,
        `${count} syntax errors`,
        count,
      );
    case "validation-exception-error":
      return ngettext(
        msgid`${count} unknown problem`,
        `${count} unknown problems`,
        count,
      );
    case "test-refusal":
      return ngettext(
        msgid`${count} reason a test can't run`,
        `${count} reasons tests can't run`,
        count,
      );
  }
}

export function getDependentErrorNodesLabel(count = 0): string {
  return count === 1 ? t`Broken dependent` : t`Broken dependents`;
}

export function getDependencyErrors(
  errors: AnalysisFindingError[],
): DependencyError[] {
  const errorByKey = new Map<string, DependencyError>();
  for (const error of errors) {
    const { error_type: type, error_detail: detail } = error;
    const key = `${type}-${detail}`;
    errorByKey.set(key, { type, detail });
  }
  return Array.from(errorByKey.values());
}

export function getDependencyErrorGroups(
  errors: DependencyError[],
): DependencyErrorGroup[] {
  const groups = new Map<AnalysisFindingErrorType, DependencyError[]>();
  for (const error of errors) {
    const group = groups.get(error.type);
    if (group != null) {
      group.push(error);
    } else {
      groups.set(error.type, [error]);
    }
  }
  return Array.from(groups.entries()).map(([type, errors]) => ({
    type,
    errors,
  }));
}

export function getDependencyErrorInfo(
  errors: DependencyError[],
): DependencyErrorInfo | undefined {
  if (errors.length === 0) {
    return undefined;
  }

  if (errors.length === 1) {
    const [error] = errors;
    const label = getErrorTypeLabel(error.type, errors.length);
    const detail = error.detail;
    return { label, detail };
  }

  const types = new Set(errors.map((error) => error.type));
  if (types.size === 1) {
    const [type] = types;
    return {
      label: getErrorTypeLabelWithCount(type, errors.length),
      detail: null,
    };
  }

  return {
    label: ngettext(
      msgid`${errors.length} problem`,
      `${errors.length} problems`,
      errors.length,
    ),
    detail: null,
  };
}

export function getDependentErrorNodesCount(
  errors: AnalysisFindingError[],
): number {
  const nodeIds = new Set();
  errors.forEach((error) => {
    nodeIds.add(
      getNodeId(error.analyzed_entity_id, error.analyzed_entity_type),
    );
  });
  return nodeIds.size;
}

export function getSearchQuery(searchValue: string): string | undefined {
  const searchQuery = searchValue.trim();
  return searchQuery.length > 0 ? searchQuery : undefined;
}
