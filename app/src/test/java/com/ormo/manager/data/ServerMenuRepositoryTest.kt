package com.ormo.manager.data

import com.ormo.manager.domain.OptionSale
import com.ormo.manager.domain.namesUsing
import com.ormo.manager.domain.saleState
import com.ormo.manager.network.ApiClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 응답 모양은 백엔드 문서를 따른 시험용 값이다. */
class ServerMenuRepositoryTest {

    private val server = MockWebServer()
    private var storeId: Long? = 3L
    private lateinit var repository: ServerMenuRepository

    @Before
    fun setUp() {
        server.start()
        repository = ServerMenuRepository(ApiClient(server.url("/")), storeId = { storeId })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun respond(data: String, status: Int = 200, code: String = "SUCCESS") {
        server.enqueue(MockResponse().setResponseCode(status).setBody("""{"code":"$code","data":$data}"""))
    }

    private fun option(id: Int, name: String, soldOut: Boolean = false) =
        """{"optionItemId":$id,"name":"$name","soldOut":$soldOut}"""

    private fun menu(id: Int, name: String, vararg options: String, soldOut: Boolean = false, status: String = "ACTIVE") =
        """{"menuId":$id,"name":"$name","status":"$status","soldOut":$soldOut,
           "optionGroups":[{"optionGroupId":${id * 10},"name":"사이즈","options":[${options.joinToString(",")}]}]}"""

    /** 두 메뉴가 "사이즈" 그룹을 쓰고, 옵션 번호는 메뉴마다 다르다. */
    private fun list(latteLargeSoldOut: Boolean = false) = respond(
        "[" + menu(1, "아메리카노", option(11, "R"), option(12, "L")) + "," +
            menu(2, "카페라떼", option(21, "R"), option(22, "L", latteLargeSoldOut), soldOut = true) + "," +
            """{"menuId":3,"name":"옛 메뉴","status":"INACTIVE","soldOut":false,"optionGroups":[]}""" + "]",
    )

    private fun load(latteLargeSoldOut: Boolean = false) = runBlocking {
        list(latteLargeSoldOut)
        assertTrue(repository.load())
        server.takeRequest()
    }

    private val large get() = repository.optionGroups.value.single().options.single { it.name == "L" }

    private fun largeSale() = large.saleState(repository.menus.value.namesUsing(repository.optionGroups.value[0], large))

    @Test
    fun list_isMapped_andOptionsWithTheSameNameAreOne() {
        list(latteLargeSoldOut = true)

        runBlocking { repository.load() }

        assertEquals("/api/v1/staff/stores/3/menus", server.takeRequest().path)
        assertEquals(MenuLoad.LOADED, repository.state.value)
        val menus = repository.menus.value
        assertEquals(listOf("1", "2", "3"), menus.map { it.id })
        assertEquals(listOf(false, true, false), menus.map { it.soldOut })
        assertEquals(listOf(false, false, true), menus.map { it.hidden })
        assertEquals(listOf("사이즈"), menus[0].optionGroups)
        val group = repository.optionGroups.value.single()
        assertTrue(group.partial)
        assertEquals(listOf("R", "L"), group.options.map { it.name })
        assertEquals("사이즈/L", large.id)
        assertEquals(listOf("아메리카노", "카페라떼"), large.menus)
        assertEquals(OptionSale.PARTLY_SOLD_OUT, largeSale())
        assertEquals(setOf("카페라떼"), large.soldOutMenus)
    }

    @Test
    fun menuSoldOut_isAppliedOnlyWhenAccepted() = runBlocking {
        load()
        respond("""{"menuId":1,"soldOut":true}""")

        assertTrue(repository.setMenuSoldOut("1", true).isSuccess)

        val request = server.takeRequest()
        assertEquals("PATCH", request.method)
        assertEquals("/api/v1/staff/stores/3/menus/1/sold-out", request.path)
        assertEquals("""{"soldOut":true}""", request.body.readUtf8())
        assertTrue(repository.menus.value[0].soldOut)

        respond("null", status = 403, code = "AUTH_004")
        assertTrue(repository.setMenuSoldOut("1", false).isFailure)
        assertTrue(repository.menus.value[0].soldOut)
        assertTrue(repository.setMenuSoldOut("999", true).isFailure)
    }

    @Test
    fun optionSoldOut_forAllMenus_sendsEachItemThatChanges() = runBlocking {
        load(latteLargeSoldOut = true)
        respond("""{"optionItemId":12,"soldOut":true}""")

        assertTrue(repository.setOptionSoldOut("사이즈/L", null, true).isSuccess)

        assertEquals("/api/v1/staff/stores/3/option-items/12/sold-out", server.takeRequest().path)
        assertEquals("이미 품절인 것은 보내지 않는다", 2, server.requestCount)
        assertTrue(large.soldOut)
        assertEquals(OptionSale.SOLD_OUT, largeSale())
    }

    @Test
    fun optionSoldOut_forOneMenu_andPartialFailure() = runBlocking {
        load()
        respond("""{"optionItemId":22,"soldOut":true}""")
        repository.setOptionSoldOut("사이즈/L", "카페라떼", true)
        assertEquals("/api/v1/staff/stores/3/option-items/22/sold-out", server.takeRequest().path)
        assertEquals(OptionSale.PARTLY_SOLD_OUT, largeSale())

        respond("""{"optionItemId":11,"soldOut":true}""")
        respond("null", status = 500, code = "C006")

        assertTrue(repository.setOptionSoldOut("사이즈/R", null, true).isFailure)

        val regular = repository.optionGroups.value.single().options.single { it.name == "R" }
        assertEquals("보낸 것까지만 반영한다", setOf("아메리카노"), regular.soldOutMenus)
    }

    @Test
    fun failure_beforeAnyList_isShown_andLaterFailureKeepsTheList() = runBlocking {
        respond("null", status = 404, code = "C004")
        assertFalse(repository.load())
        assertEquals(MenuLoad.FAILED, repository.state.value)

        load()
        respond("null", status = 500, code = "C006")
        assertFalse(repository.load())
        assertEquals(MenuLoad.LOADED, repository.state.value)
        assertEquals(3, repository.menus.value.size)
    }

    @Test
    fun anotherStore_startsEmpty_andSignedOutSendsNothing() = runBlocking {
        load()
        storeId = null
        val before = server.requestCount
        assertFalse(repository.load())
        assertEquals(before, server.requestCount)

        storeId = 4L
        respond("null", status = 500, code = "C006")
        repository.load()
        assertTrue(repository.menus.value.isEmpty())
        assertEquals(MenuLoad.FAILED, repository.state.value)
        assertNull(repository.optionGroups.value.firstOrNull())
    }
}
