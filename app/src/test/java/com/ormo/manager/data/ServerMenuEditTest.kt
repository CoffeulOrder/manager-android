package com.ormo.manager.data

import com.google.gson.JsonParser
import com.ormo.manager.domain.MenuCategory
import com.ormo.manager.domain.MenuItem
import com.ormo.manager.domain.MenuOption
import com.ormo.manager.domain.OptionGroup
import com.ormo.manager.domain.ServerCategory
import com.ormo.manager.network.ApiClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 메뉴 편집(B18 · B20 · B21). 응답 모양은 BE `docs/STAFF_MENU_API.md`를 따른 시험용 값이다. */
class ServerMenuEditTest {

    private val server = MockWebServer()
    private var proof: String? = "m1.sig"
    private lateinit var repository: ServerMenuRepository

    @Before
    fun setUp() {
        server.start()
        repository = ServerMenuRepository(ApiClient(server.url("/")), storeId = { 3L }, proof = { proof })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun respond(data: String, status: Int = 200, code: String = "SUCCESS", message: String = "") {
        server.enqueue(
            MockResponse().setResponseCode(status)
                .setBody("""{"code":"$code","message":"$message","data":$data}"""),
        )
    }

    private fun group(name: String, required: Boolean, vararg options: Pair<Int, Int>, maxSelect: Int = 1) =
        """{"optionGroupId":1,"name":"$name","required":$required,"maxSelect":$maxSelect,"options":[""" +
            options.joinToString(",") { (id, price) ->
                """{"optionItemId":$id,"name":"옵션${price}","soldOut":false,"priceDelta":$price}"""
            } + "]}"

    private fun menu(
        id: Int,
        name: String,
        price: Int = 4_000,
        groups: String = "",
        categories: String = "10",
        imageKey: String? = null,
    ): String {
        val image = if (imageKey == null) {
            ""
        } else {
            ""","imageKey":"$imageKey","imageUrl":"https://cdn.test/$imageKey""""
        }
        return """{"menuId":$id,"name":"$name","status":"ACTIVE","soldOut":false,"price":$price,
            "description":"설명","categoryIds":[$categories],"optionGroups":[$groups]$image}"""
    }

    private fun categories() = respond(
        """[{"categoryId":20,"name":"디저트","sortOrder":2},{"categoryId":10,"name":"커피","sortOrder":1}]""",
    )

    private fun load(vararg menus: String) = runBlocking {
        respond("[${menus.joinToString(",")}]")
        categories()
        assertTrue(repository.load())
        server.takeRequest()
        server.takeRequest()
    }

    private fun item(name: String, price: Int = 4_000, vararg groups: String) =
        MenuItem(name, price, MenuCategory.COFFEE, optionGroups = groups.toList())

    private fun RecordedRequest.json() = JsonParser.parseString(body.readUtf8()).asJsonObject

    @Test
    fun editableServer_givesPricesCategoriesAndOptionPrices() {
        load(
            menu(1, "아메리카노", groups = group("사이즈", false, 11 to 500)),
            menu(2, "라떼", 4_500, groups = group("사이즈", false, 21 to 500)),
            menu(3, "모카", groups = group("사이즈", false, 31 to 900, maxSelect = 2), imageKey = "stores/3/a.jpg"),
        )

        assertTrue(repository.editable.value)
        assertEquals(listOf(ServerCategory(10, "커피"), ServerCategory(20, "디저트")), repository.categories.value)
        val menus = repository.menus.value
        assertEquals(listOf(4_000, 4_500, 4_000), menus.map { it.price })
        assertEquals("설명", menus[0].description)
        assertEquals(listOf(10L), menus[0].categoryIds)
        assertEquals("https://cdn.test/stores/3/a.jpg", menus[2].photo)
        assertEquals("메뉴마다 저장한 추가금", 900, menus[2].ownOptionGroups.single().options.single().extraPrice)
        val group = repository.optionGroups.value.single()
        assertFalse(group.partial)
        assertNull("대부분의 메뉴가 하나만 고른다", group.maxCount)
        assertEquals(listOf(500, 900), group.options.map { it.extraPrice })
    }

    @Test
    fun oldServer_isNotEditable_andAsksNoCategories() = runBlocking {
        respond("""[{"menuId":1,"name":"아메리카노","status":"ACTIVE","soldOut":false,"optionGroups":[]}]""")

        assertTrue(repository.load())

        assertFalse(repository.editable.value)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun editing_waitsForCategories() = runBlocking {
        respond("[${menu(1, "아메리카노")}]")
        respond("null", status = 500, code = "C006")

        assertTrue(repository.load())

        assertFalse(repository.editable.value)
        assertEquals(1, repository.menus.value.size)
    }

    @Test
    fun newMenu_isPostedWithTheProof_andAddedFromTheAnswer() = runBlocking {
        load(menu(1, "아메리카노", groups = group("사이즈", true, 11 to 500)))
        respond(menu(2, "모카", 5_000))

        val result = repository.saveMenu(
            null,
            item("모카", 5_000, "사이즈").copy(categoryIds = listOf(20), description = ""),
        )

        assertEquals(MenuEdit.Done, result)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/staff/stores/3/menus", request.path)
        assertEquals("m1.sig", request.getHeader("X-Store-Pin-Proof"))
        assertEquals(
            JsonParser.parseString(
                """{"name":"모카","price":5000,"categoryId":20,"visible":true,"optionGroups":[
                    {"name":"사이즈","required":true,"options":[{"name":"옵션500","priceDelta":500}]}]}""",
            ),
            request.json(),
        )
        assertEquals(listOf("아메리카노", "모카"), repository.menus.value.map { it.name })
    }

    @Test
    fun update_leavesUnchangedCategoryAndOptions_andKeepsThePhoto() = runBlocking {
        load(menu(1, "아메리카노", groups = group("사이즈", false, 11 to 500), imageKey = "stores/3/a.jpg"))
        val saved = repository.menus.value.single()
        respond(menu(1, "아메리카노", 4_200, imageKey = "stores/3/a.jpg"))

        assertEquals(MenuEdit.Done, repository.saveMenu("1", saved.copy(price = 4_200, hidden = true)))

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/api/v1/staff/stores/3/menus/1", request.path)
        val body = request.json()
        assertFalse(body.has("categoryId"))
        assertFalse(body.has("optionGroups"))
        assertEquals("stores/3/a.jpg", body.get("imageKey").asString)
        assertFalse(body.get("visible").asBoolean)
        assertEquals(4_200, repository.menus.value.single().price)
    }

    @Test
    fun proofAndRefusals_areReported() = runBlocking {
        load(menu(1, "아메리카노"))
        proof = null
        assertEquals(MenuEdit.PinRequired, repository.saveMenu("1", item("아메리카노")))
        assertEquals(MenuEdit.PinRequired, repository.deleteMenu("1"))
        assertEquals("증명이 없으면 보내지 않는다", 2, server.requestCount)

        proof = "old"
        respond("null", status = 403, code = "PIN001")
        assertEquals(MenuEdit.PinRequired, repository.deleteMenu("1"))
        respond("null", status = 409, code = "MN001", message = "마감한 뒤에 바꿀 수 있어요.")
        assertEquals(MenuEdit.Rejected("마감한 뒤에 바꿀 수 있어요."), repository.deleteMenu("1"))
        respond("null", status = 500, code = "C006", message = "m")
        assertEquals(MenuEdit.Failed, repository.deleteMenu("1"))
        assertEquals(1, repository.menus.value.size)
    }

    @Test
    fun deletedMenu_comesBackToItsPlace() = runBlocking {
        load(menu(1, "가"), menu(2, "나"), menu(3, "다"))
        respond("null")

        assertEquals(MenuEdit.Done, repository.deleteMenu("2"))
        assertEquals("DELETE", server.takeRequest().method)
        assertEquals(listOf("가", "다"), repository.menus.value.map { it.name })

        respond(menu(2, "나"))
        assertEquals(MenuEdit.Done, repository.restoreMenu("2"))
        assertEquals("/api/v1/staff/stores/3/menus/2/restore", server.takeRequest().path)
        assertEquals(listOf("가", "나", "다"), repository.menus.value.map { it.name })
    }

    @Test
    fun optionGroupWithoutMenus_waits_andGoesWithTheMenuThatLinksIt() = runBlocking {
        load(menu(1, "아메리카노"))
        val syrup = OptionGroup("시럽", required = false, options = listOf(MenuOption("바닐라", 300)))

        assertEquals(MenuEdit.Kept, repository.addOptionGroup(syrup, emptyList()))
        assertEquals(2, server.requestCount)
        assertEquals(listOf("시럽"), repository.optionGroups.value.map { it.name })

        respond(menu(1, "아메리카노", groups = group("시럽", false, 41 to 300)))
        repository.saveMenu("1", repository.menus.value.single().copy(optionGroups = listOf("시럽")))

        val sent = server.takeRequest().json().getAsJsonArray("optionGroups").single().asJsonObject
        assertEquals("시럽", sent.get("name").asString)
        assertEquals(300, sent.getAsJsonArray("options")[0].asJsonObject.get("priceDelta").asInt)
        assertEquals(listOf("시럽"), repository.optionGroups.value.map { it.name })
    }

    @Test
    fun optionGroupWithMenus_isPosted_thenTheListIsReadAgain() = runBlocking {
        load(menu(1, "아메리카노"))
        val syrup = OptionGroup("시럽", required = false, options = listOf(MenuOption("바닐라", 300)))
        respond("null")
        respond("[${menu(1, "아메리카노", groups = group("시럽", false, 41 to 300))}]")
        categories()

        assertEquals(MenuEdit.Done, repository.addOptionGroup(syrup, listOf("1")))

        val request = server.takeRequest()
        assertEquals("/api/v1/staff/stores/3/option-groups", request.path)
        assertEquals("m1.sig", request.getHeader("X-Store-Pin-Proof"))
        assertEquals("[1]", request.json().getAsJsonArray("menuIds").toString())
        assertEquals(listOf("시럽"), repository.menus.value.single().optionGroups)
    }

    @Test
    fun uploadedPhoto_isSentByItsKey() = runBlocking {
        load(menu(1, "아메리카노"))
        respond("""{"imageKey":"stores/3/new.jpg","imageUrl":"https://cdn.test/stores/3/new.jpg"}""")

        val photo = repository.uploadPhoto(byteArrayOf(1, 2, 3)).getOrThrow()

        val upload = server.takeRequest()
        assertEquals("/api/v1/staff/stores/3/menu-images", upload.path)
        assertTrue(upload.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
        assertTrue(upload.body.readUtf8().contains("name=\"file\"; filename=\"menu.jpg\""))
        respond(menu(1, "아메리카노", imageKey = "stores/3/new.jpg"))
        repository.saveMenu("1", repository.menus.value.single().copy(photo = photo))
        assertEquals("stores/3/new.jpg", server.takeRequest().json().get("imageKey").asString)

        assertEquals(
            "키를 모르는 사진은 보내지 않는다",
            MenuEdit.Failed,
            repository.saveMenu("1", repository.menus.value.single().copy(photo = "/cache/local.jpg")),
        )
    }

    @Test
    fun todayOnlySoldOut_isSentOnlyWhenSoldOut() = runBlocking {
        load(menu(1, "아메리카노"))
        respond("null")
        respond("null")

        repository.setMenuSoldOut("1", true, todayOnly = true)
        repository.setMenuSoldOut("1", false, todayOnly = true)

        assertEquals("""{"soldOut":true,"todayOnly":true}""", server.takeRequest().body.readUtf8())
        assertEquals("""{"soldOut":false}""", server.takeRequest().body.readUtf8())
    }
}
