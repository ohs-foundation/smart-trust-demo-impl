/*
 * Copyright 2026 Open Health Stack Foundation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.ohs.trustdemo.control

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.github.ajalt.clikt.parameters.types.restrictTo
import com.github.ajalt.mordant.input.interactiveSelectList
import com.github.ajalt.mordant.terminal.YesNoPrompt
import io.ktor.client.engine.cio.CIO
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.Path
import kotlinx.coroutines.runBlocking

class TrustDemo : CliktCommand(name = "trust-demo") {
  override val invokeWithoutSubcommand = true

  override fun help(context: Context) = "Drive the SMART Trust demo from outside the apps."

  override fun run() {
    if (currentContext.invokedSubcommand != null) return
    val terminal = currentContext.terminal
    if (!terminal.terminalInfo.interactive) throw PrintHelpMessage(currentContext, error = true)
    Menu(
        choose = { title, options ->
          terminal.interactiveSelectList {
            title(title)
            entries(*options.toTypedArray())
            clearOnExit(true)
          }
        },
        confirm = { YesNoPrompt(it, terminal, default = false).ask() == true },
        run = { args ->
          try {
            trustDemo().parse(args)
          } catch (failed: CliktError) {
            echo(failed.message, err = true)
          }
        },
      )
      .loop()
  }
}

private class Stack(env: StackEnv, envFile: Path) {
  private val urls = StackUrls.from(env, envFile)
  val hapiUrl = urls.hapi
  val medplumUrl = urls.medplum
  val clientOrigin = urls.clientOrigin
  val secretsDir = urls.secretsDir
  val watchPort = urls.watchPort
  val onesa = FhirServer(hapiUrl, { null }, serverEngine())
  val pipeline =
    Pipeline("http://127.0.0.1:${env.optional("PIPELINE_PORT") ?: "8090"}", serverEngine())
  val keycloak by lazy {
    KeycloakAdmin(
      urls.keycloakAdmin,
      env.optional("KEYCLOAK_REALM") ?: "onesa",
      env.optional("CLI_CLIENT_ID") ?: "trust-demo-cli",
      env.require(CLI_CLIENT_SECRET),
      serverEngine(),
    )
  }
  val kesaro =
    MedplumAdmin(
      medplumUrl,
      env.require("MEDPLUM_SUPER_ADMIN_CLIENT_ID"),
      env.require("MEDPLUM_SUPER_ADMIN_CLIENT_SECRET"),
      serverEngine(),
    )
}

private const val CLI_CLIENT_SECRET = "TRUSTDEMO_CLI_CLIENT_SECRET"

// Seeding a freshly started server takes longer than CIO's 15-second default request timeout.
internal fun serverEngine() = CIO.create { requestTimeout = 900_000 }

abstract class StackCommand(name: String) : CliktCommand(name = name) {
  protected val stackEnv by
    option("--stack-env", help = "The stack's .env file")
      .path(mustExist = true)
      .default(Path("stack/.env"))
}

abstract class NewbornCommand(name: String) : StackCommand(name) {
  private val newborn by
    option(
      "--newborn",
      help = "The newborn's hospital number; default: Somsak, the IG's child or the group's",
    )
  private val group by option("--group", help = "Follow codelab group N's story").int()

  protected fun engine(onesa: FhirServer, kesaro: MedplumAdmin): StepEngine {
    val codelab = group?.let(::CodelabGroup)
    return StepEngine(
      onesa,
      kesaro,
      hospitalNumber = newborn ?: Newborn.somsak(codelab).hospitalNumber,
      scope = codelab?.let(Scope::of) ?: Scope.default(),
    )
  }
}

class ResetCommand : StackCommand("reset") {
  private val beforeJ1 by option("--before-j1", help = "Leave Somsak not yet entered").flag()
  private val group by
    option("--group", help = "Reset only codelab group N, leaving the rest untouched").int()

  override fun help(context: Context) =
    "Put both countries' servers into the story's starting state, Somsak registered."

  override fun run() = runBlocking {
    if (beforeJ1 && group != null) {
      throw UsageError("--before-j1 resets the default demo, not a group")
    }
    val env = StackEnv.load(stackEnv)
    val stack = Stack(env, stackEnv)
    val secrets = stack.secretsDir
    val codelab = group?.let(::CodelabGroup)
    val groups =
      if (codelab != null || !env.optional(CLI_CLIENT_SECRET).isNullOrBlank()) {
        codelabGroups(env, stack)
      } else null
    Reset(
        stack.onesa,
        stack.kesaro,
        env.require("TRUSTDEMO_USER_PASSWORD"),
        secrets,
        stack.watchPort,
        stack.clientOrigin,
        groups,
      )
      .run(LocalDate.now(), beforeJ1, codelab)
      .forEach { echo(it, err = true) }
    echo(
      if (codelab != null) {
        "Reset group ${codelab.number} on HAPI at ${stack.hapiUrl} and Medplum at ${stack.medplumUrl}"
      } else {
        "Reset HAPI at ${stack.hapiUrl} and Medplum at ${stack.medplumUrl}; clinic certificate in $secrets"
      }
    )
    val analytics = stack.pipeline.rebuild { echo(it) }
    if (analytics != null) echo(analytics)
  }
}

class StatusCommand : NewbornCommand("status") {
  private val current by option("--current", help = "Print only the current step").flag()

  override fun help(context: Context) = "Show the current story step, worked out from the records."

  override fun run() = runBlocking {
    val stack = Stack(StackEnv.load(stackEnv), stackEnv)
    val state = engine(stack.onesa, stack.kesaro).state()
    if (current) echo(currentStep(state))
    else {
      echo(journeyMap(state, currentContext.terminal))
      echo()
      echo(status(state))
    }
  }
}

class JourneysCommand : NewbornCommand("journeys") {
  override fun help(context: Context) =
    "Draw the journeys by app, with their standing from the records."

  override fun run() = runBlocking {
    val stack = Stack(StackEnv.load(stackEnv), stackEnv)
    echo(journeyMap(engine(stack.onesa, stack.kesaro).state(), currentContext.terminal))
  }
}

class WatchCommand : NewbornCommand("watch") {
  override fun help(context: Context) = "Follow the story live from HAPI's webhook and a poll."

  override fun run() {
    val stack = Stack(StackEnv.load(stackEnv), stackEnv)
    echo("Watching on port ${stack.watchPort}; Ctrl-C stops.")
    val terminal = currentContext.terminal
    Watch(stack.watchPort, engine(stack.onesa, stack.kesaro), render = { journeyMap(it, terminal) })
      .serve()
  }
}

class InspectCommand : NewbornCommand("inspect") {
  private val target by argument(help = "A step: J1, J2, J3a, J3b, Year, J4.0 or J4.1").optional()
  private val json by option("--json", help = "Print the records in full").flag()

  override fun help(context: Context) = "Show the records behind the current or a named step."

  override fun run() = runBlocking {
    val step = target?.let { stepNamed(it) ?: throw UsageError("no step named $it") }
    val stack = Stack(StackEnv.load(stackEnv), stackEnv)
    echo(inspect(engine(stack.onesa, stack.kesaro).state(), step, json))
  }
}

class TimeCommand : CliktCommand(name = "time") {
  override fun help(context: Context) = "Move the story's clock."

  override fun run() = Unit
}

abstract class TimeSubcommand(name: String) : StackCommand(name) {
  private val group by option("--group", help = "Move only codelab group N's story").int()

  protected fun timeMove(onesa: FhirServer, kesaro: MedplumAdmin): TimeMove {
    val codelab = group?.let(::CodelabGroup)
    val scope = codelab?.let(Scope::of) ?: Scope.default()
    val states =
      StepEngine(
        onesa,
        kesaro,
        hospitalNumber = Newborn.somsak(codelab).hospitalNumber,
        scope = scope,
      )
    return TimeMove(states, onesa, kesaro, scope = scope)
  }
}

class MoveCommand : TimeSubcommand("move") {
  private val target by argument(help = "The only supported move: J4.0")
  private val withYearDoses by
    option("--with-year-doses", help = "Also write the year's doses in Onesa").flag()
  private val dryRun by option("--dry-run", help = "Print the move and write nothing").flag()

  override fun help(context: Context) = "Shift every story date so J4.0 falls today."

  override fun run() = runBlocking {
    if (target != "J4.0") throw UsageError("only the move to J4.0 is supported, not $target")
    val stack = Stack(StackEnv.load(stackEnv), stackEnv)
    val move = timeMove(stack.onesa, stack.kesaro)
    try {
      val plan = move.plan(withYearDoses)
      echo(plan.describe())
      if (dryRun) echo("Dry run: nothing written.")
      else {
        move.apply(plan)
        echo("Moved ${plan.changes.size} dates; wrote ${plan.yearDoses.size} year doses.")
      }
    } catch (refused: MoveRefused) {
      throw CliktError(refused.message)
    }
  }
}

class MoveReadyCommand : StackCommand("move-ready") {
  override fun help(context: Context) =
    "Move the default demo and each codelab group whose story waits at the Year step to J4.0, " +
      "with the year's doses."

  override fun run() = runBlocking {
    val env = StackEnv.load(stackEnv)
    val stack = Stack(env, stackEnv)
    val states = { group: CodelabGroup? ->
      StepEngine(
        stack.onesa,
        stack.kesaro,
        hospitalNumber = Newborn.somsak(group).hospitalNumber,
        scope = group?.let(Scope::of) ?: Scope.default(),
      )
    }
    ReadyMoves(stack.onesa, stack.kesaro, states)
      .move(listOf(null) + codelabGroups(env, stack).list())
      .forEach { echo(it) }
  }
}

class ExpireConsentsCommand : TimeSubcommand("expire-consents") {
  override fun help(context: Context) = "End the current consents a minute ago."

  override fun run() = runBlocking {
    val stack = Stack(StackEnv.load(stackEnv), stackEnv)
    val move = timeMove(stack.onesa, stack.kesaro)
    val ended = move.expireConsents()
    echo(
      if (ended.isEmpty()) "No active consents to end."
      else "Ended ${ended.size} consent(s): ${ended.joinToString(", ")}"
    )
  }
}

class FamilyCommand : CliktCommand(name = "family") {
  override fun help(context: Context) = "Manage the family wallet's logins."

  override fun run() = Unit
}

class FamilyAddCommand : StackCommand("add") {
  private val patient by option("--patient", help = "The parent's Patient id on Onesa").required()
  private val username by option("--username", help = "The new login's name").required()
  private val group by
    option("--group", help = "Tag the login with codelab group N, so its reset deletes it").int()

  override fun help(context: Context) =
    "Create a family login for a registered parent, with the demo's shared password."

  override fun run() = runBlocking {
    val env = StackEnv.load(stackEnv)
    val stack = Stack(env, stackEnv)
    val login =
      Families(
          stack.onesa,
          stack.keycloak,
          env.require("TRUSTDEMO_USER_PASSWORD"),
          codelabGroups(env, stack),
        )
        .add(patient, username, group?.let(::CodelabGroup))
    echo("Created ${login.username} for ${login.patient}; the wallet will open ${login.household}.")
    echo("It signs in with the shared demo password, TRUSTDEMO_USER_PASSWORD.")
  }
}

class GroupsCommand : CliktCommand(name = "groups") {
  override fun help(context: Context) = "Manage the numbered codelab groups."

  override fun run() = Unit
}

private fun codelabGroups(env: StackEnv, stack: Stack): CodelabGroups {
  val password = env.require("TRUSTDEMO_USER_PASSWORD")
  return CodelabGroups(
    stack.onesa,
    stack.kesaro,
    GroupLogins(stack.onesa, stack.keycloak, password),
    stack.keycloak,
    password,
  )
}

class GroupsAddCommand : StackCommand("add") {
  private val count by argument(help = "How many groups to add").int().restrictTo(min = 1)

  override fun help(context: Context) =
    "Add numbered copies of the demo's cast, each with its own logins."

  override fun run() = runBlocking {
    val env = StackEnv.load(stackEnv)
    val made = codelabGroups(env, Stack(env, stackEnv)).add(count, LocalDate.now())
    echo("Added group(s) ${made.joinToString(", ")}")
    made.forEach { echo(CodelabGroup(it).describe()) }
  }
}

class GroupsListCommand : StackCommand("list") {
  override fun help(context: Context) = "List the codelab groups, their logins and story steps."

  override fun run() = runBlocking {
    val env = StackEnv.load(stackEnv)
    val stack = Stack(env, stackEnv)
    codelabGroups(env, stack).list().forEach { group ->
      val state =
        StepEngine(
            stack.onesa,
            stack.kesaro,
            hospitalNumber = group.hospitalNumber,
            scope = Scope.of(group),
          )
          .state()
      val step = StepEngine.currentStep(state)?.let { "${it.code} · ${it.title}" } ?: "done"
      echo(group.describe(step))
    }
  }
}

fun trustDemo() =
  TrustDemo()
    .subcommands(
      ResetCommand(),
      StatusCommand(),
      JourneysCommand(),
      WatchCommand(),
      QrCommand(),
      InspectCommand(),
      TimeCommand().subcommands(MoveCommand(), MoveReadyCommand(), ExpireConsentsCommand()),
      FamilyCommand().subcommands(FamilyAddCommand()),
      GroupsCommand().subcommands(GroupsAddCommand(), GroupsListCommand()),
      ApkLinkCommand(),
    )

fun main(args: Array<String>) = trustDemo().main(args)
