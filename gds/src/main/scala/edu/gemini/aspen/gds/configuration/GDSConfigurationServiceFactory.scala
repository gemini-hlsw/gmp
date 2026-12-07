package edu.gemini.aspen.gds.configuration

import cats.data.{ NonEmptyChain, ValidatedNec }
import cats.data.Validated.{ Invalid, Valid }
import cats.syntax.all._
import com.comcast.ip4s.Host
import com.comcast.ip4s.Port
import edu.gemini.aspen.giapi.data.ObservationEvent
import edu.gemini.aspen.gmp.services.PropertyHolder
import fs2.io.file.{ Path => Fs2Path }
import java.nio.file._
import java.util.logging.Logger
import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

// Validates the GDS configuration properties (from the .cfg file plus a few
// PropertyHolder values) and hands the result to configHandler.
class GDSConfigurationServiceFactory(
  propertyHolder: PropertyHolder,
  configHandler:  Option[GdsConfiguration] => Unit
) {
  private val logger = Logger.getLogger(this.getClass.getName)

  // These values come from the PropertyHolder, not the config file.
  val appendFitsExtKey = "APPEND_FITS_EXTENSION"
  val fitsSrcPathKey   = "DHS_SCIENCE_DATA_PATH"
  val fitsDestPathKey  = "DHS_PERMANENT_SCIENCE_DATA_PATH"

  def processProperties(props: Map[String, _]): Unit = {
    val keywordConfig: ValidatedNec[String, List[KeywordConfigurationItem]] =
      asString(props, "keywordsConfiguration").andThen(
        KeywordConfigurationFile.loadConfiguration(_)
      )

    val cleanupRate    = asDuration(props, "observation.cleanupRate")
    val lifespan       = asDuration(props, "observation.lifespan")
    val eventRetries   = asPosInt(props, "observation.event.retries")
    val eventSleep     = asDuration(props, "observation.event.sleep")
    val requiredEvents = GDSConfigurationServiceFactory.requiredEvents(props)
    val keywordRetries = asPosInt(props, "keyword.collection.retries")
    val keywordSleep   = asDuration(props, "keyword.collection.sleep")
    val seqexecPort    = asPort(props, "seqexec.server.port")
    val seqexecHost    = asHost(props, "seqexec.server.host")
    val fitsDelOrig    = asBool(props, "fits.deleteOriginal")

    val configValidated = (keywordConfig,
                           cleanupRate,
                           lifespan,
                           eventRetries,
                           eventSleep,
                           requiredEvents,
                           keywordRetries,
                           keywordSleep,
                           seqexecPort,
                           seqexecHost,
                           fitsSrcDir,
                           fitsDestDir,
                           fitsAddSuffix,
                           fitsSetOwner(props),
                           fitsSetPermissions(props),
                           fitsDelOrig
    ).mapN { case (kc, cr, lf, er, es, re, kr, ks, sp, sh, fsd, fdd, fas, fso, fsp, fdo) =>
      GdsConfiguration(kc,
                       ObservationConfig(cr, lf, RetryConfig(er, es), re),
                       RetryConfig(kr, ks),
                       sp,
                       sh,
                       FitsConfig(fsd, fdd, fas, fso, fsp, fdo)
      )
    }

    configValidated match {
      case Invalid(e)    =>
        logErrors(e)
        configHandler(none)
      case Valid(config) => configHandler(config.some)
    }
  }

  private def asString(props: Map[String, _], key: String): ValidatedNec[String, String] =
    props.get(key).map(_.toString).toValidNec(s"Config value missing for `$key`")

  private def asHost(props: Map[String, _], key: String): ValidatedNec[String, Host] =
    asString(props, key).andThen(s =>
      Host.fromString(s).toValidNec(s"Invalid host name `$s` for `$key`")
    )

  private def asPort(props: Map[String, _], key: String): ValidatedNec[String, Port] =
    asString(props, key).andThen(s =>
      Port.fromString(s).toValidNec(s"Invalid port value`$s` for `$key`. Must be a positive integer.")
    )

  private def asPosInt(props: Map[String, _], key: String): ValidatedNec[String, Int] =
    asString(props, key).andThen(s =>
      s.toIntOption
        .flatMap(i => if (i > 0) i.some else none)
        .toValidNec(s"Invalid positive integer `$s` for `$key`")
    )

  private def asBool(props: Map[String, _], key: String): ValidatedNec[String, Boolean] =
    asString(props, key).andThen(s =>
      s.toBooleanOption.toValidNec(s"Invalid boolean `$s` for `$key`")
    )

  private def asDuration(props: Map[String, _], key: String): ValidatedNec[String, FiniteDuration] =
    asString(props, key).andThen(s =>
      durationFromString(s).toValidNec(s"Invalid duration `$s` for `$key`")
    )

  private def durationFromString(s: String): Option[FiniteDuration] =
    Try(Duration(s)) match {
      case Failure(_)        => none
      case Success(duration) =>
        Option.when(duration.isFinite)(duration.asInstanceOf[FiniteDuration])
    }

  private def fitsSrcDir: ValidatedNec[String, Fs2Path]  = dirFromPropHolder(fitsSrcPathKey)
  private def fitsDestDir: ValidatedNec[String, Fs2Path] = dirFromPropHolder(fitsDestPathKey)

  // PropertyHolder shouldn't return null, but...
  private def propHolderValue(key: String): ValidatedNec[String, String] =
    Option(propertyHolder.getProperty(key))
      .toValidNec(s"Value for PropertyHolder sevice key `$key` cannot be null.")

  private def dirFromPropHolder(key: String): ValidatedNec[String, Fs2Path] =
    propHolderValue(key).andThen { dir =>
      Try {
        // Not using FS2 io here, because it would introduce an `F[_]', which would not work well at
        // this point in osgi
        val path = Paths.get(dir)
        if (path.toFile().isDirectory()) path.validNec
        else
          s"Value `$dir` for PropertyHolder service key `$key` is not a valid directory".invalidNec
      } match {
        case Failure(e)     =>
          s"Error creating Path for PropertyHolder service key `$key`, value `$dir`: ${e.getMessage}".invalidNec
        case Success(value) => value.map(p => Fs2Path.fromNioPath(p))
      }
    }

  private def fitsAddSuffix: ValidatedNec[String, Boolean] =
    propHolderValue(appendFitsExtKey).andThen { s =>
      s.toBooleanOption
        .toValidNec(
          s"Invalid boolean `$s` for PropertyHolder service key `$appendFitsExtKey`"
        )
    }

  private def fitsSetOwner(props: Map[String, _]): ValidatedNec[String, Option[SetOwnerConfig]] =
    asBool(props, "fits.setOwner").andThen { b =>
      if (b) {
        val owner = asString(props, "fits.setOwner.owner")
        val sudo  = asBool(props, "fits.setOwner.useSudo")
        (owner, sudo).mapN { case (o, s) => SetOwnerConfig(o, s).some }
      } else none.validNec
    }

  private def fitsSetPermissions(
    props: Map[String, _]
  ): ValidatedNec[String, Option[SetPermissionsConfig]] =
    asBool(props, "fits.setPermissions").andThen { b =>
      if (b) {
        // validate the permissions format?
        val perms = asString(props, "fits.setPermissions.permissions")
        val sudo  = asBool(props, "fits.setPermissions.useSudo")
        (perms, sudo).mapN { case (p, s) => SetPermissionsConfig(p, s).some }
      } else none.validNec
    }

  private def logErrors(errors: NonEmptyChain[String]): Unit = {
    val message =
      if (errors.length === 1)
        s"GDS configuration file error: ${errors.head}"
      else {
        val eString =
          errors.zipWithIndex.map { case (msg, idx) => s"${idx + 1}: $msg" }.mkString_("\n\t")
        s"GDS Configuration file has ${errors.length} errors:\n\t$eString"
      }
    logger.severe(message)
  }
}

object GDSConfigurationServiceFactory {
  val RequiredEventsKey = "observation.requiredEvents"

  def requiredEvents(props: Map[String, _]): ValidatedNec[String, Set[ObservationEvent]] =
    props.get(RequiredEventsKey) match {
      case None        => ObservationConfig.DefaultRequiredEvents.validNec
      case Some(value) =>
        value.toString
          .split(",")
          .toList
          .map(_.trim)
          .traverse(name =>
            ObservationEvent.values
              .find(_.name == name)
              .toValidNec(s"Unknown observation event `$name` for `$RequiredEventsKey`")
          )
          .map(_.toSet)
    }
}
