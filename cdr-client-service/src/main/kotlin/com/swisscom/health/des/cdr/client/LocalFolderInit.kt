package com.swisscom.health.des.cdr.client

import com.swisscom.health.des.cdr.client.ConfigInit.removeWorldAccess
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.nio.file.Path
import kotlin.io.path.absolute
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile

/**
 * Fills in a blank `client.local-folder` in the external SpringBoot configuration file with a default download staging
 * directory, so a fresh installation does not have to be configured manually before downloads can work.
 *
 * The default directory is `$STATE_DIRECTORY/inflight` if the `STATE_DIRECTORY` environment variable is set (systemd
 * services on Linux), otherwise `inflight` next to the configuration file; if the configuration file resides in a
 * directory named `conf`, then `inflight` is placed next to that `conf` directory.
 *
 * If the directory cannot be created, the path is persisted anyway, so the service starts and the configuration
 * validation reports the missing directory. If the configuration file cannot be read or updated, `client.local-folder`
 * stays blank and the service fails to start until the configuration file is fixed manually.
 */
internal object LocalFolderInit {
    internal const val INFLIGHT_DIR_NAME = "inflight"
    private const val CONF_DIR_NAME = "conf"
    private const val STATE_DIRECTORY_ENV = "STATE_DIRECTORY"
    private const val PROPERTY_NAME_CLIENT = "client"
    private const val PROPERTY_NAME_LOCAL_FOLDER = "local-folder"

    /**
     * @param configFile the external SpringBoot configuration file
     * @param stateDirectory value of the systemd `STATE_DIRECTORY` environment variable, if any
     */
    fun initLocalFolder(configFile: Path, stateDirectory: String? = System.getenv(STATE_DIRECTORY_ENV)) {
        if (!configFile.isRegularFile()) {
            logMsg { "Configuration file '$configFile' does not exist, skipping initialization of '$PROPERTY_NAME_CLIENT.$PROPERTY_NAME_LOCAL_FOLDER'" }
            return
        }

        runCatching {
            val configRoot: ObjectNode = ConfigYaml.read(configFile)
            val clientNode: ObjectNode? = configRoot[PROPERTY_NAME_CLIENT] as? ObjectNode
            val currentValue: String? = clientNode?.get(PROPERTY_NAME_LOCAL_FOLDER)?.takeUnless { it.isNull }?.asString()

            when {
                clientNode == null -> {
                    logMsg {
                        "WARNING! No '$PROPERTY_NAME_CLIENT' section in '$configFile'; '$PROPERTY_NAME_CLIENT.$PROPERTY_NAME_LOCAL_FOLDER' stays unset " +
                                "and the service cannot start until the configuration file is fixed"
                    }
                }

                !currentValue.isNullOrBlank() -> Unit

                else -> {
                    val localFolder: Path = defaultLocalFolder(configFile, stateDirectory)
                    createLocalFolder(localFolder)
                    clientNode.put(PROPERTY_NAME_LOCAL_FOLDER, localFolder.toString())
                    ConfigYaml.write(configFile, configRoot)
                    logMsg { "Set '$PROPERTY_NAME_CLIENT.$PROPERTY_NAME_LOCAL_FOLDER' to '$localFolder' in '$configFile'" }
                }
            }
        }.onFailure { e ->
            logMsg {
                "WARNING! Could not set '$PROPERTY_NAME_CLIENT.$PROPERTY_NAME_LOCAL_FOLDER' in '$configFile'; the service cannot start " +
                        "until the file is readable and writable for the service account or an absolute folder path is set manually: $e"
            }
        }
    }

    fun defaultLocalFolder(configFile: Path, stateDirectory: String?): Path {
        val baseDir: Path = stateDirectory
            // systemd may pass several colon separated directories
            ?.split(File.pathSeparatorChar)
            ?.firstOrNull { it.isNotBlank() }
            ?.let { Path.of(it) }
            ?: configFile.absolute().parent.let { configDir: Path ->
                // moving up if parent folder is called "conf" because of how the manual installation guide suggests to place the configuration file
                if (configDir.fileName?.toString() == CONF_DIR_NAME) configDir.parent ?: configDir else configDir
            }
        return baseDir.resolve(INFLIGHT_DIR_NAME).absolute()
    }

    private fun createLocalFolder(localFolder: Path) {
        runCatching {
            localFolder.createDirectories()
            localFolder.removeWorldAccess()
        }.onFailure { e ->
            logMsg {
                "WARNING! Could not create or secure the download folder '$localFolder'; please create it manually and grant the " +
                        "service account read/write access: $e"
            }
        }
    }
}
