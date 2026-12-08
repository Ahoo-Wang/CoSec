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

@file:OptIn(InternalCoSecApi::class)

package me.ahoo.cosec.openapi.generator

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.servers.Server
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.document.Catalog
import me.ahoo.cosec.document.CatalogGroup
import me.ahoo.cosec.document.CatalogPermission
import me.ahoo.cosec.document.DocumentCompileException
import me.ahoo.cosec.document.PolicyDocument
import me.ahoo.cosec.document.PolicyDocumentCompiler
import me.ahoo.cosec.document.route.Route
import me.ahoo.cosec.document.route.RouteMap
import me.ahoo.cosec.document.route.RouteMapCodec
import me.ahoo.cosec.document.route.RouteMapDocument
import me.ahoo.cosec.document.route.RouteMapException
import me.ahoo.cosec.engine.pattern.PatternEscapes
import me.ahoo.cosec.model.decision.DocumentKind
import java.time.Instant

/** An OpenAPI document the generator cannot turn into routes and actions; it names the operation. */
internal class OpenAPIGenerationException(
    message: String,
    cause: Throwable? = null
) : IllegalArgumentException(message, cause)

/**
 * Generates a service's route map and its app document from its OpenAPI document (RFC 0005 §5.3), so that policies
 * name `service:verb` actions instead of paths:
 *
 * - `service` is `info.title`, or `info.x-cosec-service`;
 * - each operation is one route: its path is the path of its servers followed by the operation's (the operation's own
 *   `servers`, else its Path Item's, else the document's, as the specification has them override one another), its `action`
 *   is `<service>:<operationId>`, or the operation's `x-cosec-action`; its `resource` is `<service>/{<variable>}/...`,
 *   every path variable in order (`<service>` without one), or `x-cosec-resource`;
 * - the app document (app = service) holds a catalog, one group per tag, whose entries are short-form permissions
 *   (RFC 0012 §4): `<verb>` with the action, allowing it on any resource, which the compiler writes out as the policy
 *   `perm:<service>/<verb>`. The groups are not `spaced`, so a permission applies in the default space only; an app that
 *   uses spaces marks its groups `spaced` when it reviews the document. Roles and role bindings are the operator's.
 *
 * A path whose Path Item is a `$ref` (OpenAPI 3.1) stands for the item `#/components/pathItems/<name>` names, followed
 * through further references.
 *
 * Generation fails ([OpenAPIGenerationException]) on an operation without an action, an `operationId` used twice,
 * a route map that would not load (two operations one request could match; see [RouteMap]), and on a Path Item `$ref`
 * it cannot resolve: a target that does not exist, a loop, a reference to anything but a path item of this document
 * (a file, a URL, another part of the document), or operations beside the `$ref`, which the specification leaves
 * undefined. A document that dropped or guessed those operations would grant less or more than the API describes. The
 * same goes for servers: an operation whose servers do not come to one path (different paths, a server variable in the
 * path, a URL whose path cannot be told) fails generation, naming the operation, and never gets a guessed prefix.
 */
@InternalCoSecApi
object OpenAPIServiceGenerator {
    const val SERVICE_EXTENSION = "x-cosec-service"
    const val ACTION_EXTENSION = "x-cosec-action"
    const val RESOURCE_EXTENSION = "x-cosec-resource"
    const val DEFAULT_GROUP = "default"
    private const val PATH_ITEM_REFERENCE = "#/components/pathItems/"
    private val PATH_ITEM_NAME = Regex("""[A-Za-z0-9._-]+""")

    /** RFC 3986 appendix B: scheme, authority, path, query, fragment. */
    private val URL_REFERENCE =
        Regex("""^(?:([^:/?#]+):)?(?://([^/?#]*))?([^?#]*)(?:\?([^#]*))?(?:#(.*))?$""", RegexOption.DOT_MATCHES_ALL)
    private const val PATH_GROUP = 3
    private val VARIABLE = Regex("""\{([^{}]+)}""")

    /** One operation, as generated. */
    @InternalCoSecApi
    class GeneratedOperation(val route: Route, val operation: Operation)

    fun service(openAPI: OpenAPI): String =
        (openAPI.info?.extensions?.get(SERVICE_EXTENSION) as? String ?: openAPI.info?.title)
            ?.takeIf { it.isNotBlank() }
            ?: throw OpenAPIGenerationException("The OpenAPI document names no service: set info.title or info.$SERVICE_EXTENSION")

    /**
     * The routes of [openAPI]'s operations, as the host decides requests: at the document's `servers` path, without
     * [contextPath] (`server.servlet.context-path`, `spring.webflux.base-path`), which springdoc writes into the server
     * URL but the host does not authorize.
     */
    fun operations(openAPI: OpenAPI, contextPath: String = ""): List<GeneratedOperation> {
        val service = service(openAPI)
        val context = contextPath.trim().trim('/').let { if (it.isEmpty()) "" else "/$it" }
        val operationIds = HashSet<String>()
        return openAPI.paths.orEmpty().flatMap { (relative, item) ->
            val resolved = resolve(openAPI, relative, item)
            resolved.readOperationsMap().map { (method, operation) ->
                // The operation's servers override the Path Item's, which override the document's (OpenAPI 3.1 §4.8.10).
                val servers = operation.servers.orEmpty().ifEmpty { resolved.servers.orEmpty() }
                    .ifEmpty { openAPI.servers.orEmpty() }
                val written = withoutContextPath(serverPath(servers, "${method.name} $relative"), context) + relative
                val path = pattern(written)
                val where = "${method.name} $written"
                operation.operationId?.let { id ->
                    if (!operationIds.add(
                            id
                        )
                    ) {
                        throw OpenAPIGenerationException("$where: operationId [$id] is used twice")
                    }
                }
                val action = extension(operation, ACTION_EXTENSION)
                    ?: operation.operationId?.let { "$service:$it" }
                    ?: throw OpenAPIGenerationException("$where: the operation has neither an operationId nor $ACTION_EXTENSION")
                // Every variable, in order: the last alone would name every user's avatar of one size alike (round 2 L4).
                val resource = extension(operation, RESOURCE_EXTENSION)
                    ?: VARIABLE.findAll(written).map { "{${it.groupValues[1]}}" }.toList().takeIf { it.isNotEmpty() }
                        ?.joinToString("/", prefix = "$service/")
                    ?: service
                GeneratedOperation(Route(method.name, path, action, resource), operation)
            }
        }
    }

    /**
     * [path], a URL path of the spec, as a route writes it (`DOC-15`): its templates `{name}` as captures, and every other
     * character as the text it is. A spec path is a literal but for its templates, so a `*` or a `?` in it is a
     * character, not a wildcard, and a reserved character is escaped; a `\` matches no request path, and the route map
     * refuses it (PIP-14).
     */
    private fun pattern(path: String): String {
        val written = StringBuilder(path.length)
        var at = 0
        for (template in VARIABLE.findAll(path)) {
            written.append(PatternEscapes.escape(path.substring(at, template.range.first))).append(template.value)
            at = template.range.last + 1
        }
        return written.append(PatternEscapes.escape(path.substring(at))).toString()
    }

    /** The route map; checked as a host loads it, so a map that would not load is never generated. */
    fun routeMap(openAPI: OpenAPI, contextPath: String = ""): RouteMapDocument {
        val document = RouteMapDocument(service(openAPI), operations(openAPI, contextPath).map { it.route })
        try {
            RouteMapCodec.load(listOf("generated" to RouteMapCodec.encode(document)))
        } catch (error: RouteMapException) {
            throw OpenAPIGenerationException(error.message.orEmpty(), error)
        }
        return document
    }

    /** The app document of the service: its catalog of short-form permissions, compiled before it is returned. */
    fun appDocument(openAPI: OpenAPI, revision: Long = 1, publishedAt: Instant = Instant.now()): PolicyDocument {
        val service = service(openAPI)
        val operations = operations(openAPI)
        val permissions = LinkedHashMap<String, Pair<String, Operation>>()
        for (generated in operations) {
            val (actionService, verb) = generated.route.action.split(
                ':',
                limit = 2
            ).let { it[0] to it.getOrElse(1) { "" } }
            if (actionService != service) {
                throw OpenAPIGenerationException(
                    "${generated.route.method} ${generated.route.path}: action [${generated.route.action}] is not of " +
                        "service [$service]; its permission belongs to that service's app document",
                )
            }
            permissions.putIfAbsent(verb, generated.route.action to generated.operation)
        }
        val groups = LinkedHashMap<String, MutableList<CatalogPermission>>()
        for ((verb, value) in permissions) {
            val operation = value.second
            val permission = CatalogPermission(
                verb,
                operation.summary?.ifBlank { null },
                operation.description?.ifBlank { null },
                actions = listOf(value.first),
            )
            groups.getOrPut(operation.tags?.firstOrNull() ?: DEFAULT_GROUP) { ArrayList() } += permission
        }
        val document = PolicyDocument(
            DocumentKind.APP,
            service,
            revision,
            publishedAt,
            emptyList(),
            emptyList(),
            Catalog(groups.map { (name, entries) -> CatalogGroup(name, permissions = entries) }),
        )
        try {
            PolicyDocumentCompiler().compile(document)
        } catch (error: DocumentCompileException) {
            throw OpenAPIGenerationException("The app document of [$service] does not compile: ${error.message}", error)
        }
        return document
    }

    /**
     * The path of [servers], which an operation's path is relative to (round 2 L4): requests arrive at `/api/v1/orders/1`
     * for a server `/api/v1` and a path `/orders/{id}`, and a map without the prefix matches none of them. Empty without
     * servers or with a server at the root. Refused, naming [where]: servers with different paths, a path holding a
     * server variable, and a URL whose path cannot be told: which one the host serves cannot be said.
     */
    private fun serverPath(servers: List<Server>, where: String): String {
        val paths = servers.map { pathOf(it.url.orEmpty(), where) }.toSet()
        if (paths.size > 1) {
            throw OpenAPIGenerationException(
                "$where: the servers have different paths ${paths.sorted()}: generate for one of them"
            )
        }
        val path = paths.firstOrNull().orEmpty()
        if ('{' in path) {
            throw OpenAPIGenerationException(
                "$where: the server path [$path] holds a server variable: resolve it before generating"
            )
        }
        return path
    }

    /** [path] without [context], which the host removes before it decides; [path] when it is not under [context]. */
    private fun withoutContextPath(path: String, context: String): String {
        val under = context.isNotEmpty() && (path == context || path.startsWith("$context/"))
        return if (under) path.substring(context.length) else path
    }

    /**
     * The path of a server [url], by its components as RFC 3986 splits a reference (appendix B): `https://host/api`,
     * `//host/api` (a network-path reference, which omits the scheme) and `/api` all have the path `/api`. The path has no
     * trailing `/`, and neither the query nor the fragment. A path that does not start with `/` (`api`, or `host:8080/api`
     * read as a scheme and a path) is relative to the place the document was fetched from, which is not known: refused,
     * as is a path with a dot segment.
     */
    private fun pathOf(url: String, where: String): String {
        val path = URL_REFERENCE.matchEntire(url)?.groupValues?.get(PATH_GROUP).orEmpty().trimEnd('/')
        if (path.isNotEmpty() && !path.startsWith('/')) {
            throw OpenAPIGenerationException(
                "$where: the server URL [$url] has the path [$path], which is relative to where the document was " +
                    "fetched from: write the server's path, starting with /",
            )
        }
        if (path.split('/').any { it == "." || it == ".." }) {
            throw OpenAPIGenerationException("$where: the server URL [$url] has a dot segment in its path [$path]")
        }
        return path
    }

    /** The item [path] stands for: [item], or the component its `$ref` names, through further references. */
    private fun resolve(openAPI: OpenAPI, path: String, item: PathItem): PathItem {
        val original = item.`$ref` ?: return item
        val followed = LinkedHashSet<String>()
        var current = item
        var reference = original
        while (true) {
            if (current.readOperationsMap().isNotEmpty()) {
                reject(
                    path,
                    "[$reference] has operations beside it; the OpenAPI specification leaves that undefined, so none " +
                        "is guessed: put them in the referenced item, or inline it",
                )
            }
            val name = reference.removePrefix(PATH_ITEM_REFERENCE)
            if (!reference.startsWith(PATH_ITEM_REFERENCE) || !PATH_ITEM_NAME.matches(name)) {
                reject(
                    path,
                    "[$reference] is not supported: only a path item of this document, ${PATH_ITEM_REFERENCE}<name>, " +
                        "is resolved; resolve other references before generating",
                )
            }
            if (!followed.add(name)) {
                reject(path, "[$original] refers to itself through ${followed.joinToString(" -> ")} -> $name")
            }
            current = openAPI.components?.pathItems?.get(name)
                ?: reject(path, "[$reference] names no such path item in components.pathItems")
            reference = current.`$ref` ?: return current
        }
    }

    private fun reject(path: String, message: String): Nothing =
        throw OpenAPIGenerationException("$path: $message")

    private fun extension(operation: Operation, name: String): String? =
        (operation.extensions?.get(name) as? String)?.takeIf { it.isNotBlank() }
}
