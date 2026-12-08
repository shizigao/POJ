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
