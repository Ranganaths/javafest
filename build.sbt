ThisBuild / scalaVersion := "3.9.0"

lazy val root = (project in file("."))
  .settings(
    name := "jev-customer-support",
    version := "0.1.0",
    libraryDependencies ++= Seq(
      // The published POM of zio-decisions declares `org.scala-lang:scala-reflect:3.9.0`
      // and `org.scala-lang:scalap:3.9.0`, which are Scala 2.13 artifacts and do not
      // exist for Scala 3. Excluding them keeps resolution working; the Scala 3
      // compiler is supplied below.
      ("com.jamesward" %% "zio-decisions" % "0.2.0")
        .exclude("org.scala-lang", "scala-reflect")
        .exclude("org.scala-lang", "scalap"),
      "org.scala-lang"     %% "scala3-library"  % "3.9.0",
      "dev.zio"             %% "zio"            % "2.1.27",
      "dev.zio"             %% "zio-http"       % "3.11.6",
      // The PDF example reads text out of a PDF locally, before the text ever
      // reaches the decision model. See `docs/pdf/PdfReader.scala`.
      "org.apache.pdfbox"    % "pdfbox"         % "3.0.7",
      "dev.zio"             %% "zio-test"       % "2.1.27" % Test,
      "dev.zio"             %% "zio-test-sbt"   % "2.1.27" % Test
    ),
    run / fork                := true,
    run / connectInput        := true,
    // There are three runnable examples: `support.Main` (tickets),
    // `docs.pdf.PdfMain` (PDFs) and `compare.CompareMain` (System One vs
    // System Two). Without this, `sbt run` finds them all and prompts for a
    // choice, which breaks the non-interactive `run-local.sh`. The ticket
    // example stays the default; the others are picked by name:
    //   sbt 'runMain docs.pdf.PdfMain'
    //   sbt 'runMain compare.CompareMain'
    Compile / mainClass       := Some("support.Main"),
    Test / fork               := true,
    Test / testForkedParallel := false,
    scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked")
  )
