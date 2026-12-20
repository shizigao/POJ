export interface LoginResponse {
  accessToken: string;
  expiresIn: number;
}

export interface UserProfile {
  id: string;
  username: string;
  nickname: string | null;
  role: string;
}

export interface ProblemSummary {
  id: string;
  title: string;
}

export interface Page<T> {
  page: number;
  size: number;
  total: number;
  records: T[];
}

export interface ProblemExample {
  input: string;
  output: string;
}

export interface ProblemDetail extends ProblemSummary {
  statement: string;
  inputDescription: string;
  outputDescription: string;
  timeLimitMs: number;
  memoryLimitMb: number;
  examples: ProblemExample[];
}

export type SubmissionStatus =
  | "PENDING"
  | "RUNNING"
  | "AC"
  | "WA"
  | "CE"
  | "RE"
  | "TLE"
  | "OLE"
  | "SYSTEM_ERROR";

export interface SubmissionCreated {
  id: string;
  status: SubmissionStatus;
}

export interface SubmissionSummary extends SubmissionCreated {
  problemId: string;
  language: string;
  createdAt: string;
}

export interface SubmissionDetail {
  submission: SubmissionSummary;
  sourceCode: string;
}

export type ProblemStatus = "DRAFT" | "PUBLISHED";

export interface AdminProblemSummary extends ProblemSummary {
  status: ProblemStatus;
  updatedAt: string;
}

export interface CreateProblemTestCase {
  sample: boolean;
  input: string;
  expectedOutput: string;
}

export interface CreateProblemRequest {
  title: string;
  statement: string;
  inputDescription: string;
  outputDescription: string;
  timeLimitMs: number;
  memoryLimitMb: number;
  testCases: CreateProblemTestCase[];
}

export interface ProblemCreated {
  id: string;
}

export interface AdminProblemDetail {
  problem: ProblemDetail;
  status: ProblemStatus;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
  testCases: (CreateProblemTestCase & { caseNo: number })[];
}


export interface RankingEntry {
  rank: number
  userId: string
  displayName: string
  solved: number
}

export interface Ranking {
  top: RankingEntry[]
  me: RankingEntry | null
}
