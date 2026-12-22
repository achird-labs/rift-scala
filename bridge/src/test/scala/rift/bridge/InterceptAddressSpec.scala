package rift.bridge

import java.net.{InetSocketAddress, URI}

import munit.FunSuite

/** #213 — `ConnectConfig.interceptAddress` reaches rift-java's `ConnectOptions` remapping hook, and
  * `InterceptConnector.engineAddress` reads back the engine-side bind the hook remapped. Read
  * through the built facade objects, so these pin what rift-java will actually dial and report.
  */
class InterceptAddressSpec extends FunSuite:

  private val admin = URI.create("http://127.0.0.1:2525")

  test("interceptAddress maps the engine-side port to the address this client dials"):
    val c = ConnectConfig(
      adminUri = admin,
      interceptAddress = Some(port => InetSocketAddress.createUnresolved("10.0.0.5", 40000 + port))
    )
    val mapped = c.toOptions.interceptAddress().get.apply(8080)
    assertEquals((mapped.getHostString, mapped.getPort), ("10.0.0.5", 48080))

  test("a throwing interceptAddress surfaces from the facade hook, not swallowed"):
    val c = ConnectConfig(
      adminUri = admin,
      interceptAddress = Some(port => throw IllegalArgumentException(s"port $port is not exposed"))
    )
    val hook = c.toOptions.interceptAddress().get
    val thrown = intercept[IllegalArgumentException](hook.apply(0))
    assertEquals(thrown.getMessage, "port 0 is not exposed")

  test("engineAddress reads the engine-reported bind through the connector"):
    val fake = new InterceptGate.BuilderRecordingIntercept
    val bound = URI.create("http://0.0.0.0:8080")
    fake.engineAnswer = java.util.Optional.of(bound)
    assertEquals(InterceptGate.connector(fake).engineAddress, Some(bound))

  test("engineAddress is None when the facade reports none (an attached listener)"):
    val fake = new InterceptGate.BuilderRecordingIntercept
    assertEquals(InterceptGate.connector(fake).engineAddress, None)
