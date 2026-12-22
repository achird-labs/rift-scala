package rift.zio.testkit

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

import zio.*
import zio.test.*

import rift.RiftError
import rift.dsl.*
import rift.model.{FlowId, Port}
import rift.zio.Rift
import rift.zio.testkit.aspects as riftAspects

/** The zio handle members #212 added — `name`, public `recordedPage`/`recordedSince` on the
  * imposter and the space, and space `recorded(matching)` — against a live embedded engine, with
  * the per-flow scenario reads they sit beside. The zio module has no embedded smoke spec of its
  * own, so this lives with the testkit's other live specs.
  */
object HandleParityLiveSpec extends ZIOSpecDefault:

  private val http = HttpClient.newHttpClient()

  private def send(port: Port, path: String, flow: String): Task[Int] = ZIO.attemptBlocking {
    val req = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:${Port.value(port)}$path"))
      .header("X-Flow", flow)
      .build()
    http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode()
  }

  private def flow(id: String): FlowId =
    FlowId.from(id).fold(e => throw new IllegalStateException(e), identity)

  def spec = suite("zio handle parity, live (#212)")(
    test("name, filtered and paged imposter and space reads, per-flow scenario state") {
      val (alice, bob) = (flow("alice"), flow("bob"))
      val invoice =
        scenario("invoice").when("Started", get("/pay")).respond(ok).goTo("Paid").stubs.head
      ZIO.scoped {
        for
          env <- Rift.embedded.build
          rift = env.get[Rift]
          imp <- rift.create(
            imposter("parity").record.flowState(inMemoryFlowState.flowIdFromHeader("X-Flow"))
          )
          name <- imp.name
          _ <- imp.space(alice).addStub(invoice)
          _ <- imp.space(bob).addStub(invoice)
          _ <- imp.space(alice).addStub(get("/other").reply(ok))
          _ <- imp.scenarios.setState("invoice", "Paid", alice)
          _ <- imp.scenarios.setState("invoice", "Shipped", bob)
          aliceState <- imp.scenarios.state("invoice", alice)
          bobState <- imp.scenarios.state("invoice", bob)
          unknown <- imp.scenarios.state("nope", alice).either
          aliceStubs <- imp.space(alice).stubs
          bobStubs <- imp.space(bob).stubs
          _ <- send(imp.port, "/pay", "alice")
          _ <- send(imp.port, "/other", "alice")
          // bob's `/other` must not show in alice's space: a flow-blind read would return it too
          _ <- send(imp.port, "/other", "bob")
          matched <- imp.space(alice).recorded(get("/other"))
          spacePage <- imp.space(alice).recordedPage()
          impPage <- imp.recordedPage()
          cursor <- ZIO
            .fromOption(spacePage.nextIndex)
            .orElseFail(new IllegalStateException("no cursor"))
          impCursor <- ZIO
            .fromOption(impPage.nextIndex)
            .orElseFail(new IllegalStateException("no cursor"))
          _ <- send(imp.port, "/pay", "bob")
          _ <- send(imp.port, "/other", "alice")
          spaceNewer <- imp.space(alice).recordedSince(cursor)
          impNewer <- imp.recordedSince(impCursor)
          _ <- imp.delete
        yield assertTrue(
          name == Some("parity"),
          (aliceStubs.size, bobStubs.size) == (2, 1),
          aliceState == "Paid",
          bobState == "Shipped",
          unknown.left.exists(_.isInstanceOf[RiftError.InvalidDefinition]),
          matched.map(_.path) == Chunk("/other"),
          spacePage.requests.map(_.path) == Vector("/pay", "/other"),
          impPage.requests.map(_.path) == Vector("/pay", "/other", "/other"),
          spaceNewer.requests.map(_.path) == Vector("/other"),
          impNewer.requests.map(_.path) == Vector("/pay", "/other")
        )
      }
    }
  ) @@ riftAspects.embeddedOnly
