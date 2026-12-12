import { createContext, use } from "react";
import type { LoginRequest, RegisterRequest, Role } from "../types";

// Kept apart from AuthContext.tsx (the provider) so that file exports only components, which
// Vite's fast refresh needs to hot-swap it.

export interface AuthUser {
  username: string;
  email: string;
  role: Role;
}

export interface AuthContextValue {
  user: AuthUser | null;
  isAuthenticated: boolean;
  isAdmin: boolean;
  login: (request: LoginRequest) => Promise<void>;
  register: (request: RegisterRequest) => Promise<void>;
  logout: () => void;
  /** Why the user was signed out automatically (inactivity, expired token), shown on the login page. */
  signOutReason: string | null;
  /** Seconds until the inactivity sign-out, while the warning is showing; otherwise null. */
  idleSecondsLeft: number | null;
  /** Counts as activity: dismisses the inactivity warning in every window. */
  stayActive: () => void;
}

export const AuthContext = createContext<AuthContextValue | undefined>(undefined);

export function useAuth(): AuthContextValue {
  const context = use(AuthContext);
  if (!context) throw new Error("useAuth must be used within an AuthProvider");
  return context;
}
