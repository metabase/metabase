import type {
  TestSuiteMember,
  TestSuiteRunStoredMember,
} from "metabase-types/api";

export type SuiteMemberRow = {
  id: string;
  testType: string;
  testEntityId: string;
  member: TestSuiteMember | undefined;
  outcome: TestSuiteRunStoredMember | undefined;
};
