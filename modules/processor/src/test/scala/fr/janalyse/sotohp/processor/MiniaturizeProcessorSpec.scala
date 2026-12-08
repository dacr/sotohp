package fr.janalyse.sotohp.processor

import fr.janalyse.sotohp.core.OriginalBuilder.originalFromFile
import zio.*
import zio.test.*

object MiniaturizeProcessorSpec extends BaseSpecDefault with TestDatasets {

  def suiteFaces = suite("Faces processor")(
    test("standard scenario") {
      for {
        original  <- ZIO.from(originalFromFile(datasetFacesFakeStore, datasetFacesFileMondement))
        processor <- FacesProcessor.allocate()
        result    <- processor.extractFaces(original)
      } yield assertTrue(
        result.status.successful,
        result.faces.size == 9
      )
    } @@ TestAspect.ifEnvSet("PHOTOS_FLTMIA_BASE_URL") // fltmia serves the models
  )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suiteFaces @@ TestAspect.sequential

}
