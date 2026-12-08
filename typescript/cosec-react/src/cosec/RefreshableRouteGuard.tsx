/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import type { RouteGuardProps } from './RouteGuard.js';
import type { ReactNode } from 'react';
import { useEffect, useState } from 'react';
import type {
  JwtCompositeToken,
  JwtTokenManager,
} from '@ahoo-wang/cosec-fetcher';
import { useSecurityContext } from './SecurityContext.js';

export interface RefreshableRouteGuardProps extends Omit<
  RouteGuardProps,
  'onUnauthorized'
> {
  refreshing?: ReactNode;
  tokenManager: JwtTokenManager;
}

function tokenFingerprint(token: JwtCompositeToken | null): string | null {
  if (!token) return null;
  return JSON.stringify([
    token.sessionId,
    token.token.accessToken,
    token.token.refreshToken,
  ]);
}

export function RefreshableRouteGuard({
  children,
  fallback,
  refreshing,
  tokenManager,
}: RefreshableRouteGuardProps): ReactNode {
  const { authenticated } = useSecurityContext();
  const refreshable =
    tokenManager.isRefreshNeeded && tokenManager.isRefreshable;
  // The token being refreshed, keyed by value fingerprint rather than object
  // identity: TokenStorage.reload() parses a fresh instance for legacy records
  // without a persisted sessionId, and a session that replaces it still gets a
  // refresh of its own.
  const refreshTokenKey = refreshable
    ? tokenFingerprint(tokenManager.currentToken)
    : null;
  // A failed refresh that leaves the token in storage (a network failure or
  // a 5xx keeps the session: RefreshUnavailableError) changes nothing the
  // guard re-renders on, so without this it would show `refreshing` forever.
  // It is recorded for its token only: a later session is not failed by it.
  const [failedTokenKey, setFailedTokenKey] = useState<string | null>(null);
  const refreshFailed =
    refreshTokenKey !== null && failedTokenKey === refreshTokenKey;

  useEffect(() => {
    if (!refreshTokenKey) {
      return;
    }
    let current = true;
    tokenManager.refresh().catch(error => {
      // The refresh of a session that is no longer the guard's.
      if (!current) return;
      // The name and message only: an error can hold the request that
      // carried a token, and a console is often captured by a reporter.
      console.error(describe(error));
      setFailedTokenKey(refreshTokenKey);
    });
    return () => {
      current = false;
    };
  }, [refreshTokenKey, tokenManager]);

  if (authenticated) {
    return <>{children}</>;
  }

  if (!refreshTokenKey || refreshFailed) {
    return <>{fallback}</>;
  }
  const refreshingNode = refreshing ?? <p>Refreshing...</p>;
  return <>{refreshingNode}</>;
}

function describe(error: unknown): string {
  return error instanceof Error
    ? `${error.name}: ${error.message}`
    : 'Refresh failed.';
}
