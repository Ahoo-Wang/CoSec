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

import { Fetcher, FetchExchange } from '@ahoo-wang/fetcher';
import { SerialTypedEventBus } from '@ahoo-wang/fetcher-eventbus';
import { InMemoryStorage } from '@ahoo-wang/fetcher-storage';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  AuthorizationRequestInterceptor,
  AuthorizationResponseInterceptor,
  CoSecConfigurer,
  CoSecHeaders,
  CoSecProblemType,
  JwtCompositeToken,
  JwtTokenManager,
  TOKEN_SESSION_ATTRIBUTE,
  TokenStorage,
  type CompositeToken,
} from '../src';

const jwt = (sub: string, exp: number, jti: string) =>
  `e30.${btoa(JSON.stringify({ sub, exp, jti }))}.signature`;

function fakeLocks() {
  const tails = new Map<string, Promise<unknown>>();
  return {
    request<T>(name: string, callback: () => Promise<T>): Promise<T> {
      const result = (tails.get(name) ?? Promise.resolve()).then(() =>
        callback(),
      );
      tails.set(
        name,
        result.catch(() => undefined),
      );
      return result;
    },
  };
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (error: unknown) => void;
  const promise = new Promise<T>((yes, no) => {
    resolve = yes;
    reject = no;
  });
  return { promise, resolve, reject };
}

function problem401(slug: string): Response {
  return new Response(
    JSON.stringify({
      type: `https://cosec.ahoo.me/problems/${slug}`,
      title: 'Unauthorized',
      status: 401,
    }),
    {
      status: 401,
      headers: { 'content-type': 'application/problem+json' },
    },
  );
}

/**
 * Simulates a TokenStorage whose reload() always yields a fresh JwtCompositeToken
 * instance with the same value/sessionId (as documented in refreshSession.ts).
 */
class FreshReloadTokenStorage extends TokenStorage {
  private freshCache: JwtCompositeToken | null | undefined;

  override get(): JwtCompositeToken | null {
    if (this.freshCache !== undefined) return this.freshCache;
    return super.get();
  }

  override set(value: JwtCompositeToken): void {
    this.freshCache = undefined;
    super.set(value);
  }

  override remove(): void {
    this.freshCache = undefined;
    super.remove();
  }

  override reload(): JwtCompositeToken | null {
    const current = super.reload();
    this.freshCache = current
      ? new JwtCompositeToken(
          { ...current.token },
          current.earlyPeriod,
          current.sessionId,
        )
      : null;
    return this.freshCache;
  }
}

describe('legacy stored records across TokenStorage.reload() (H6)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  function setupLegacyLocalStorage(pair: CompositeToken) {
    const rawStorage = new InMemoryStorage();
    vi.stubGlobal('window', { localStorage: rawStorage });
    vi.stubGlobal('navigator', { locks: fakeLocks() });
    // Legacy record written without sessionId.
    rawStorage.setItem('cosec-token', JSON.stringify(pair));
    const tokenStorage = new FreshReloadTokenStorage({
      key: 'cosec-token',
      storage: rawStorage,
      eventBus: new SerialTypedEventBus('legacy-reload'),
    });
    return { rawStorage, tokenStorage };
  }

  it('coalesces concurrent 401 retries without spurious onUnauthorized when reload() yields a fresh instance', async () => {
    const now = Math.floor(Date.now() / 1000);
    const legacyPair: CompositeToken = {
      accessToken: jwt('alice', now + 60, 'acc-1'),
      refreshToken: jwt('alice', now + 3600, 'ref-1'),
    };
    const refreshedPair: CompositeToken = {
      accessToken: jwt('alice', now + 600, 'acc-2'),
      refreshToken: jwt('alice', now + 7200, 'ref-2'),
    };
    const { tokenStorage } = setupLegacyLocalStorage(legacyPair);

    // Confirm precondition: reload() returns a fresh object instance with the same legacy sessionId.
    const initial = tokenStorage.get()!;
    const reloaded = tokenStorage.reload()!;
    expect(reloaded).not.toBe(initial);
    expect(reloaded.sessionId).toBe(initial.sessionId);
    expect(reloaded.sessionId).toMatch(/^legacy:/);

    const req1Response = deferred<Response>();
    const req2Response = deferred<Response>();
    const refreshAnswer = deferred<CompositeToken>();
    const refreshCalls: CompositeToken[] = [];
    const authHeadersSeen: string[] = [];
    let firstAttemptCount = 0;

    const fetcher = new Fetcher({
      baseURL: 'https://api.test',
      fetch: async (_input, init) => {
        const auth =
          new Headers(init?.headers).get(CoSecHeaders.AUTHORIZATION) ?? '';
        authHeadersSeen.push(auth);
        if (auth === `Bearer ${refreshedPair.accessToken}`) {
          return new Response(JSON.stringify({ ok: true }), {
            status: 200,
            headers: { 'content-type': 'application/json' },
          });
        }
        firstAttemptCount++;
        return firstAttemptCount === 1
          ? req1Response.promise
          : req2Response.promise;
      },
    });
    const onUnauthorized = vi.fn();
    new CoSecConfigurer({
      tokenStorage,
      tokenRefresher: {
        refresh: async token => {
          refreshCalls.push(token);
          return refreshAnswer.promise;
        },
      },
      onUnauthorized,
    }).applyTo(fetcher);

    // Send both concurrent requests with the same legacy token instance.
    const p1 = fetcher.get('/orders/1');
    const p2 = fetcher.get('/orders/2');
    await vi.waitFor(() => expect(firstAttemptCount).toBe(2));

    // Request 1 fails with 401 first and enters startRefresh -> adoptStoredToken() -> reload() (fresh instance B).
    req1Response.resolve(problem401(CoSecProblemType.TOKEN_EXPIRED));
    await vi.waitFor(() => expect(refreshCalls).toHaveLength(1));

    // While request 1's refresh is still in flight (and storage cache now holds instance B !== A),
    // request 2 gets 401 and must wait on the in-flight refresh rather than immediately retrying with expired B.
    req2Response.resolve(problem401(CoSecProblemType.TOKEN_EXPIRED));
    await new Promise(resolve => setTimeout(resolve, 10));
    expect(authHeadersSeen).toEqual([
      `Bearer ${legacyPair.accessToken}`,
      `Bearer ${legacyPair.accessToken}`,
    ]);

    refreshAnswer.resolve(refreshedPair);
    const [r1, r2] = await Promise.all([p1, p2]);
    expect(r1.status).toBe(200);
    expect(r2.status).toBe(200);
    expect(refreshCalls).toHaveLength(1);
    expect(onUnauthorized).not.toHaveBeenCalled();

    tokenStorage.destroy();
    tokenStorage.eventBus.destroy();
  });

  it('coalesces concurrent proactive refreshes across reload() on a legacy record', async () => {
    const now = Math.floor(Date.now() / 1000);
    const legacyPair: CompositeToken = {
      accessToken: jwt('alice', now - 60, 'acc-1'),
      refreshToken: jwt('alice', now + 3600, 'ref-1'),
    };
    const refreshedPair: CompositeToken = {
      accessToken: jwt('alice', now + 600, 'acc-2'),
      refreshToken: jwt('alice', now + 7200, 'ref-2'),
    };
    const { tokenStorage } = setupLegacyLocalStorage(legacyPair);

    const refreshAnswer = deferred<CompositeToken>();
    const refreshSpy = vi.fn(() => refreshAnswer.promise);
    const manager = new JwtTokenManager(tokenStorage, { refresh: refreshSpy });

    const before = tokenStorage.get()!;
    const first = manager.refresh();
    await vi.waitFor(() => expect(refreshSpy).toHaveBeenCalledTimes(1));
    // adoptStoredToken() called reload(), replacing cached object A with fresh object B.
    expect(tokenStorage.get()).not.toBe(before);
    const second = manager.refresh();

    refreshAnswer.resolve(refreshedPair);
    await Promise.all([first, second]);

    expect(refreshSpy).toHaveBeenCalledTimes(1);
    expect(tokenStorage.get()?.token).toEqual(refreshedPair);

    tokenStorage.destroy();
    tokenStorage.eventBus.destroy();
  });

  it('does not attempt refresh on 401 when a non-refreshable legacy token was reloaded into a new instance', async () => {
    const now = Math.floor(Date.now() / 1000);
    const deadLegacyPair: CompositeToken = {
      accessToken: jwt('alice', now - 120, 'acc-dead'),
      refreshToken: jwt('alice', now - 60, 'ref-dead'),
    };
    const { tokenStorage } = setupLegacyLocalStorage(deadLegacyPair);

    const refreshSpy = vi.fn(async () => deadLegacyPair);
    const tokenManager = new JwtTokenManager(tokenStorage, {
      refresh: refreshSpy,
    });
    const reqInterceptor = new AuthorizationRequestInterceptor({
      tokenManager,
    });
    const resInterceptor = new AuthorizationResponseInterceptor({
      tokenManager,
    });

    const fetcher = new Fetcher({ baseURL: 'https://api.test' });
    const exchange = new FetchExchange({
      fetcher,
      request: { url: 'https://api.test/orders', headers: {} },
    });

    await reqInterceptor.intercept(exchange);
    const initialToken = exchange.attributes.get(TOKEN_SESSION_ATTRIBUTE);
    // Simulate reload() producing a distinct object instance for the same legacy pair.
    const reloaded = tokenStorage.reload();
    expect(reloaded).not.toBe(initialToken);

    exchange.response = problem401(CoSecProblemType.TOKEN_EXPIRED);
    await resInterceptor.intercept(exchange);
    expect(refreshSpy).not.toHaveBeenCalled();

    tokenStorage.destroy();
    tokenStorage.eventBus.destroy();
  });
});
