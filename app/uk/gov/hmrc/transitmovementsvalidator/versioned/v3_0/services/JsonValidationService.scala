/*
 * Copyright 2023 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package uk.gov.hmrc.transitmovementsvalidator.versioned.v3_0.services

import cats.data.EitherT
import cats.data.NonEmptyList
import com.networknt.schema.path.PathType
import com.networknt.schema.SchemaRegistryConfig
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import com.networknt.schema.dialect.Dialect
import com.networknt.schema.dialect.Dialects
import com.networknt.schema.Schema
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.Error
import tools.jackson.core.exc.StreamReadException
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.scaladsl.StreamConverters
import org.apache.pekko.util.ByteString
import play.api.Logging
import tools.jackson.databind.json.JsonMapper
import uk.gov.hmrc.transitmovementsvalidator.models.errors.ValidationError.FailedToParse
import uk.gov.hmrc.transitmovementsvalidator.models.errors.ValidationError.JsonFailedValidation
import uk.gov.hmrc.transitmovementsvalidator.models.errors.ValidationError.Unexpected
import uk.gov.hmrc.transitmovementsvalidator.models.errors.JsonSchemaValidationError
import uk.gov.hmrc.transitmovementsvalidator.models.errors.ValidationError
import uk.gov.hmrc.transitmovementsvalidator.utils.jsonformats.DateFormat
import uk.gov.hmrc.transitmovementsvalidator.utils.jsonformats.DateTimeFormat
import uk.gov.hmrc.transitmovementsvalidator.versioned.v3_0.models.MessageType
import javax.inject.Inject
import scala.concurrent.duration.DurationInt
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.jdk.CollectionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.Using

object JsonValidationService {

  private lazy val formatOverrides = Dialect
    .builder(Dialects.getDraft7.getId, Dialects.getDraft7)
    .format(DateFormat)
    .format(DateTimeFormat)
    .build()

  lazy val factory: SchemaRegistry =
    SchemaRegistry.withDialect(
      formatOverrides,
      builder =>
        builder.schemaRegistryConfig(
          SchemaRegistryConfig
            .builder()
            .pathType(PathType.JSON_PATH)
            .build()
        )
    )

  private[services] def normaliseJsonPath(path: String): String = {
    val pattern = """^\$\['([^']+)'\]""".r

    val normalisedPath = pattern.findPrefixMatchOf(path) match {
      case Some(m) =>
        s"$$.${m.group(1)}${path.substring(m.end)}"
      case None =>
        path
    }

    normalisedPath.replace("['@PhaseID']", ".@PhaseID")
  }

  private[services] def formatSchemaLocation(schemaLocation: String, messageKey: String): String =
    messageKey match {
      case "format.date" | "format.date-time" =>
        schemaLocation.stripSuffix("/format")
      case _ =>
        schemaLocation
    }

  private[services] def formatValidationError(path: String, messageKey: String, message: String, property: String): String = {
    val normalisedPath = normaliseJsonPath(path)

    messageKey match {
      case "format.date" =>
        s"$normalisedPath: does not match the date pattern - date provided is invalid."
      case "format.date-time" =>
        s"$normalisedPath: does not match the date-time pattern - date or time provided is invalid."
      case "required" if property != null =>
        s"$normalisedPath.$property: is missing but it is required"
      case "additionalProperties" if property != null =>
        s"$normalisedPath.$property: is not defined in the schema and the schema does not allow additional properties"
      case "maxLength" =>
        s"$normalisedPath: ${message.replace("must be at most", "may only be")}"
      case "enum" =>
        s"$normalisedPath: ${message.replace("\"", "")}"
      case _ =>
        s"$normalisedPath: $message"

    }
  }
}

class JsonValidationService @Inject() extends Logging {
  import JsonValidationService.formatSchemaLocation
  import JsonValidationService.formatValidationError

  private val mapper = JsonMapper
    .builder()
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .build()

  private val schemaValidators = MessageType.values
    .map(
      msgType => msgType.code -> JsonValidationService.factory.getSchema(getClass.getResourceAsStream(msgType.jsonSchemaPath))
    )
    .toMap

  def validate(messageType: MessageType, source: Source[ByteString, ?])(implicit
    materializer: Materializer,
    ec: ExecutionContext
  ): EitherT[Future, ValidationError, Unit] =
    EitherT {
      val schemaValidator = schemaValidators(messageType.code)
      validateJson(source, schemaValidator) match {
        case Success(errors) if errors.isEmpty => Future.successful(Right(()))
        case Success(errors)                   =>
          val validationErrors = errors.map {
            e =>
              JsonSchemaValidationError(
                formatSchemaLocation(e.getSchemaLocation.toString, e.getMessageKey),
                formatValidationError(e.getInstanceLocation.toString, e.getMessageKey, e.getMessage, e.getProperty)
              )
          }

          Future.successful(Left(JsonFailedValidation(NonEmptyList.fromListUnsafe(validationErrors))))
        case Failure(thr: StreamReadException) => Future.successful(Left(FailedToParse(stripSource(thr.getMessage))))
        case Failure(thr)                      =>
          logger
            .error(s"Validate Json Internal server error occurred : $thr", thr)
          Future.successful(Left(Unexpected(Some(thr))))
      }
    }

  private def validateJson(source: Source[ByteString, ?], schemaValidator: Schema)(implicit materializer: Materializer): Try[List[Error]] =
    Using(source.runWith(StreamConverters.asInputStream(20.seconds))) {
      jsonInput =>
        val jsonNode: JsonNode = mapper.readTree(jsonInput)
        schemaValidator.validate(jsonNode).asScala.toList
    }

  // Unfortunately, the JsonParseException contains an implementation detail that's just going to confuse
  // software developers. So, we'll replace the string containing the "source" with nothing, so that the
  // message reads "at [line: x, column: y]".
  //
  // I looked for a better way to do this by trying to alter how the ObjectMapper worked, but the only solution
  // that I could see was to use reflection to get the message without the location and construct that manually,
  // but that's more trouble than it's worth.
  //
  // A test will break if this stops working due to upgrades.
  def stripSource(message: String): String =
    message.replace("Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); ", "")

}
