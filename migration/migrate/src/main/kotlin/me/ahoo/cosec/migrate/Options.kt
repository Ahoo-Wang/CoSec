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

package me.ahoo.cosec.migrate

import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.cocache.DEFAULT_KEY_PREFIX
import java.nio.file.Files
import java.nio.file.Path

/**
 * `--name value` and `--name=value` pairs and `--flag`s; a repeated or unknown option is a usage error, and so is a
 * value that starts with `--` (the next option, with its value forgotten): write `--name=--value` for such a value.
 * With [readable], reading an option outside it is a defect of the command, never a usage error.
 */
internal class Options(
    private val values: Map<String, String>,
    private val flags: Set<String>,
    private val readable: Set<String>? = null,
) {
    fun value(name: String): String? = values[readable(name)]

    fun required(name: String): String = values[readable(name)] ?: throw UsageException("Missing --$name.")

    fun flag(name: String): Boolean = readable(name) in flags

    /**
     * `--key-prefix`, defaulting to [DEFAULT_KEY_PREFIX]. Refuses a blank value (or one of `:` only) before any command
     * touches Redis: `--key-prefix=` would otherwise look under `:api-key:*`, find nothing and report success.
     */
    fun keyPrefix(): String = value("key-prefix")?.also { prefix ->
        if (prefix.isBlank() || prefix.trimEnd(':').isBlank()) {
            throw UsageException(
                "--key-prefix is blank: give the deployment's key prefix, or omit it for $DEFAULT_KEY_PREFIX."
            )
        }
    } ?: DEFAULT_KEY_PREFIX

    /** These options, of which the command may read only [names]: its table in [OPTIONS]. */
    fun readableOnly(names: Set<String>): Options = Options(values, flags, names)

    private fun readable(name: String): String {
        check(readable == null || name in readable) { "The command reads --$name, which its table does not list." }
        return name
    }

    /** Every option given, valued or not. */
    val names: Set<String> get() = values.keys + flags

    /**
     * The Redis URIs given, whatever the command reads: only so that nothing printed shows their credentials
     * ([RedisUris]), never as input.
     */
    val redisUris: List<String> get() = REDIS_URIS.mapNotNull { values[it] }

    companion object {
        private val VALUED = setOf(
            "from-redis", "from-files", "key-prefix", "out", "partition", "to-redis", "in",
            "rate-limit-rules", "platform-admin", "redis", "role-prefix", "app",
            "memberships", "blacklist", "grant-to-principal", "file", "document", "revision", "confirm", "prefix", "limit",
        )
        private val FLAGS = setOf("resume", "force", "dry-run", "cluster")
        private val REDIS_URIS = listOf("to-redis", "from-redis", "redis")

        /** The options that wrote break-glass, gone with it (RC1-27): what to do instead. */
        private val REMOVED = setOf("root-enabled", "root-id", "root-expires-at", "break-glass-max-duration")

        /** A Redis URI option's value that names the environment variable holding the URI (DR2-M-6). */
        const val FROM_ENVIRONMENT = "env:"

        /** A Redis URI option's value that names the file holding the URI, as a mounted Secret is (DR2-M-6). */
        const val FROM_FILE = "file:"

        /**
         * The options of [args]. A Redis URI option (`--to-redis`, `--from-redis`, `--redis`) may name where its URI is
         * instead of holding it, `env:<VARIABLE>` or `file:<path>`, so that its password is not on the command line,
         * which the node's process list shows; [environment] reads the variables.
         */
        fun parse(args: List<String>, environment: (String) -> String? = System::getenv): Options {
            val values = HashMap<String, String>()
            val flags = HashSet<String>()
            var i = 0
            while (i < args.size) {
                require(args[i].startsWith("--")) { "Unexpected argument [${args[i]}]." }
                val (name, attached) = args[i].substring(2).split('=', limit = 2).let { it[0] to it.getOrNull(1) }
                when (name) {
                    in FLAGS -> {
                        require(attached == null) { "--$name takes no value." }
                        require(flags.add(name)) { "--$name is given twice." }
                    }
                    in VALUED -> {
                        val value = attached ?: args.getOrNull(i + 1)?.takeUnless { it.startsWith("--") }?.also { i++ }
                        require(value != null) { "--$name needs a value (--$name=value, if it starts with --)." }
                        require(values.put(name, value) == null) { "--$name is given twice." }
                    }
                    in REMOVED -> throw IllegalArgumentException(
                        "--$name was removed: cosec-migrate writes no break-glass binding. After the switch, " +
                            "request break-glass through the control plane, by two people."
                    )

                    else -> throw IllegalArgumentException("Unknown option [--$name].")
                }
                i++
            }
            REDIS_URIS.forEach { name -> values[name]?.let { values[name] = resolved(name, it, environment) } }
            return Options(values, flags)
        }

        /** [value] of option [name], or the URI it names; what it reads is never in a message. */
        private fun resolved(name: String, value: String, environment: (String) -> String?): String = when {
            value.startsWith(FROM_ENVIRONMENT) -> {
                val variable = value.removePrefix(FROM_ENVIRONMENT)
                environment(variable)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("--$name $value: the environment has no $variable, or it is empty.")
            }
            value.startsWith(FROM_FILE) -> {
                val path = Path.of(value.removePrefix(FROM_FILE))
                require(Files.isRegularFile(path)) { "--$name $value: no such file." }
                Files.readString(path).trim().takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("--$name $value: the file is empty.")
            }
            else -> value
        }
    }
}
