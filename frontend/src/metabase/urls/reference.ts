import type { FieldId, SegmentId } from "metabase-types/api";

import { appendNameSlug } from "./utils";

export function referenceSegments() {
  return "/reference/segments";
}

export type ReferenceSegmentUrlOpts = {
  id: SegmentId;
  name?: string;
};

export function referenceSegment({ id, name }: ReferenceSegmentUrlOpts) {
  return `${referenceSegments()}/${appendNameSlug(id, name)}`;
}

export type ReferenceSegmentFieldsUrlOpts = {
  id: SegmentId;
  name?: string;
};

export function referenceSegmentFields({
  id,
  name,
}: ReferenceSegmentFieldsUrlOpts) {
  return `${referenceSegment({ id, name })}/fields`;
}

export type ReferenceSegmentFieldUrlOpts = {
  id: SegmentId;
  name?: string;
};

export function referenceSegmentField(
  { id, name }: ReferenceSegmentFieldUrlOpts,
  fieldId: FieldId,
) {
  return `${referenceSegmentFields({ id, name })}/${fieldId}`;
}

export type ReferenceSegmentQuestionsUrlOpts = {
  id: SegmentId;
  name?: string;
};

export function referenceSegmentQuestions({
  id,
  name,
}: ReferenceSegmentQuestionsUrlOpts) {
  return `${referenceSegment({ id, name })}/questions`;
}

export type ReferenceSegmentRevisionsUrlOpts = {
  id: SegmentId;
  name?: string;
};

export function referenceSegmentRevisions({
  id,
  name,
}: ReferenceSegmentRevisionsUrlOpts) {
  return `${referenceSegment({ id, name })}/revisions`;
}
