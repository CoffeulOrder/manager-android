package com.ormo.manager.data

import com.google.gson.reflect.TypeToken
import com.ormo.manager.domain.MenuCategory
import com.ormo.manager.domain.MenuItem
import com.ormo.manager.domain.MenuOption
import com.ormo.manager.domain.OptionGroup
import com.ormo.manager.domain.ServerCategory
import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.ApiCode
import com.ormo.manager.network.ApiException
import com.ormo.manager.network.HttpMethod
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody

enum class MenuLoad { LOADING, LOADED, FAILED }

/** 메뉴를 바꿔 달라는 요청의 결과 */
sealed interface MenuEdit {
    data object Done : MenuEdit

    /** 아직 서버에 보내지 않았다. 메뉴에 연결해 저장할 때 함께 간다. */
    data object Kept : MenuEdit

    /** 2차 비밀번호 증명이 없거나 끝났다. */
    data object PinRequired : MenuEdit

    /** 서버가 이유를 말하며 거절했다(마감 아님 · 같은 이름 · 입력값). */
    data class Rejected(val message: String) : MenuEdit

    data object Failed : MenuEdit
}

/** 서버의 메뉴 목록 · 품절 · 편집 */
interface MenuGateway {
    val menus: StateFlow<List<MenuItem>>
    val optionGroups: StateFlow<List<OptionGroup>>

    /** 한 번이라도 받았으면 [MenuLoad.LOADED]이고, 그 뒤의 실패는 받은 목록을 그대로 둔다. */
    val state: StateFlow<MenuLoad>

    /** 서버가 메뉴 추가 · 수정을 지원하는지. 목록을 받기 전과 옛 서버는 false */
    val editable: StateFlow<Boolean>

    /** 메뉴 분류. 보여줄 순서대로 */
    val categories: StateFlow<List<ServerCategory>>

    suspend fun load(): Boolean

    /**
     * @param menuId [com.ormo.manager.domain.MenuItem.id]
     * @param todayOnly 다음 날 서버가 품절을 푼다. [editable]인 서버만 안다.
     */
    suspend fun setMenuSoldOut(menuId: String, soldOut: Boolean, todayOnly: Boolean = false): Result<Unit>

    /**
     * @param optionId [com.ormo.manager.domain.MenuOption.id]
     * @param menuName null이면 그 옵션을 쓰는 모든 메뉴
     */
    suspend fun setOptionSoldOut(optionId: String, menuName: String?, soldOut: Boolean): Result<Unit>

    /** @param menuId null이면 새 메뉴 */
    suspend fun saveMenu(menuId: String?, item: MenuItem): MenuEdit

    suspend fun deleteMenu(menuId: String): MenuEdit

    /** 방금 삭제한 메뉴를 되돌린다. */
    suspend fun restoreMenu(menuId: String): MenuEdit

    suspend fun addOptionGroup(group: OptionGroup, menuIds: List<String>): MenuEdit

    /** 성공하면 [MenuItem.photo]에 넣을 값(사진 주소)을 준다. */
    suspend fun uploadPhoto(jpeg: ByteArray): Result<String>
}

/** MS-12 응답의 항목. [price]부터는 메뉴 편집을 지원하는 서버만 준다. */
private data class MenuDto(
    val menuId: Long?,
    val name: String?,
    val status: String?,
    val soldOut: Boolean?,
    val optionGroups: List<GroupDto?>?,
    val price: Int?,
    val description: String?,
    val imageKey: String?,
    val imageUrl: String?,
    val categoryIds: List<Long?>?,
)

private data class GroupDto(
    val name: String?,
    val options: List<OptionDto?>?,
    val required: Boolean?,
    val maxSelect: Int?,
)

private data class OptionDto(val optionItemId: Long?, val name: String?, val soldOut: Boolean?, val priceDelta: Int?)

private data class CategoryDto(val categoryId: Long?, val name: String?, val sortOrder: Int?)

private data class UploadDto(val imageKey: String?, val imageUrl: String?)

private data class OptionRequest(val name: String, val priceDelta: Int)

private data class GroupRequest(val name: String, val required: Boolean, val options: List<OptionRequest>)

private data class MenuRequest(
    val name: String,
    val price: Int,
    val description: String?,
    /** null이면 지금 분류를 둔다. */
    val categoryId: Long?,
    /** null이면 사진을 없앤다. */
    val imageKey: String?,
    val visible: Boolean,
    /** null이면 지금 연결을 둔다. */
    val optionGroups: List<GroupRequest>?,
)

private data class NewGroupRequest(val group: GroupRequest, val menuIds: List<Long>)

private data class ServerOption(val itemId: Long, val name: String, val soldOut: Boolean, val priceDelta: Int)

private data class ServerGroup(
    val name: String,
    val required: Boolean,
    val maxSelect: Int,
    val options: List<ServerOption>,
)

private data class ServerMenu(
    val menuId: Long,
    val name: String,
    val hidden: Boolean,
    val soldOut: Boolean,
    val groups: List<ServerGroup>,
    val price: Int,
    val description: String,
    val imageKey: String?,
    val imageUrl: String?,
    val categoryIds: List<Long>,
) {
    /** 화면의 사진 값. 주소가 없으면 키를 둬서 저장할 때 사진이 사라지지 않게 한다. */
    val photo: String? get() = imageKey?.let { imageUrl ?: it }
}

private fun optionId(group: String, option: String) = "$group/$option"

private fun MenuDto.toMenu(): ServerMenu? {
    return ServerMenu(
        menuId = menuId ?: return null,
        name = name ?: return null,
        hidden = status != "ACTIVE",
        soldOut = soldOut == true,
        groups = optionGroups.orEmpty().filterNotNull().mapNotNull { group ->
            val options = group.options.orEmpty().filterNotNull().mapNotNull { option ->
                ServerOption(
                    itemId = option.optionItemId ?: return@mapNotNull null,
                    name = option.name ?: return@mapNotNull null,
                    soldOut = option.soldOut == true,
                    priceDelta = option.priceDelta ?: 0,
                )
            }
            // 항목이 없는 그룹은 고를 것이 없어 보이지 않는다.
            if (options.isEmpty()) return@mapNotNull null
            ServerGroup(
                name = group.name ?: return@mapNotNull null,
                required = group.required == true,
                maxSelect = group.maxSelect ?: 1,
                options = options,
            )
        },
        price = price ?: 0,
        description = description.orEmpty(),
        imageKey = imageKey?.takeIf { it.isNotBlank() },
        imageUrl = imageUrl,
        categoryIds = categoryIds.orEmpty().filterNotNull(),
    )
}

private fun ServerGroup.toRequest() =
    GroupRequest(name, required, options.map { OptionRequest(it.name, it.priceDelta) })

private fun OptionGroup.toRequest() =
    GroupRequest(name, required, options.map { OptionRequest(it.name, it.extraPrice) })

/** 가장 많이 나온 값. 같으면 먼저 나온 것 */
private fun <T> List<T>.mostCommon(): T = groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key

/**
 * 직원용 메뉴 목록 · 품절 변경(MS-12 · 13 · 14)과 편집(B18 · B20 · B21).
 *
 * 편집은 목록에 가격이 오는 서버만 지원한다. 옛 서버는 가격 · 분류 · 사진 · 필수 여부를 주지 않아
 * 화면이 그 자리를 비우고, 추가 · 수정은 "준비 중"이다.
 *
 * 서버의 옵션은 메뉴마다 따로 있어, 그룹 이름과 옵션 이름이 같으면 한 옵션으로 묶어 보여주고
 * 품절을 바꿀 때는 메뉴마다 보낸다. 그룹을 다른 메뉴에 연결할 때는 가장 많이 쓰는 구성을 보낸다.
 *
 * 메인 스레드에서만 부른다.
 *
 * @param storeId 로그인한 매장. 로그인하지 않았으면 null
 * @param proof 메뉴를 바꿀 때 보내는 2차 비밀번호 증명. 없으면 null
 */
class ServerMenuRepository(
    private val api: ApiClient,
    private val storeId: () -> Long?,
    private val proof: () -> String? = { null },
) : MenuGateway {

    private var raw: List<ServerMenu> = emptyList()
    private var loadedStore: Long? = null

    /** 서버를 바꾼 횟수. 그 전에 물어본 목록은 늦게 와도 버린다. */
    private var changes = 0

    /** 아직 어느 메뉴에도 연결하지 않아 서버에 없는 새 옵션 그룹 */
    private var drafts: List<OptionGroup> = emptyList()

    /** 사진 값(주소) → 서버의 사진 키 */
    private val imageKeys = mutableMapOf<String, String>()

    /** 삭제한 메뉴 번호 → 있던 자리 */
    private val removedAt = mutableMapOf<Long, Int>()

    private val menuState = MutableStateFlow<List<MenuItem>>(emptyList())
    private val groupState = MutableStateFlow<List<OptionGroup>>(emptyList())
    private val loadState = MutableStateFlow(MenuLoad.LOADING)
    private val editableState = MutableStateFlow(false)
    private val categoryState = MutableStateFlow<List<ServerCategory>>(emptyList())

    override val menus: StateFlow<List<MenuItem>> = menuState.asStateFlow()
    override val optionGroups: StateFlow<List<OptionGroup>> = groupState.asStateFlow()
    override val state: StateFlow<MenuLoad> = loadState.asStateFlow()
    override val editable: StateFlow<Boolean> = editableState.asStateFlow()
    override val categories: StateFlow<List<ServerCategory>> = categoryState.asStateFlow()

    override suspend fun load(): Boolean {
        val id = storeId() ?: return false
        if (id != loadedStore) {
            loadedStore = id
            drafts = emptyList()
            imageKeys.clear()
            removedAt.clear()
            editableState.value = false
            categoryState.value = emptyList()
            publish(emptyList())
            loadState.value = MenuLoad.LOADING
        }
        val before = changes
        val result = api.send<List<MenuDto?>>(
            method = HttpMethod.GET,
            path = "/api/v1/staff/stores/$id/menus",
            type = object : TypeToken<List<MenuDto?>>() {}.type,
        )
        if (id != loadedStore) return false
        val received = result.getOrNull()?.data
        if (received == null) {
            if (loadState.value != MenuLoad.LOADED) loadState.value = MenuLoad.FAILED
            return false
        }
        // 편집을 지원하는 서버는 가격을 준다. 메뉴가 하나도 없으면 알 수 없어 지원한다고 본다.
        val priced = received.filterNotNull().all { it.price != null }
        val categoriesKnown = priced && loadCategories(id)
        if (id != loadedStore) return false
        editableState.value = priced && (categoriesKnown || editableState.value)
        if (before == changes) publish(received.mapNotNull { it?.toMenu() })
        loadState.value = MenuLoad.LOADED
        return true
    }

    /** 분류를 모르면 새 메뉴를 만들 수 없어, 받기 전에는 편집을 열지 않는다. */
    private suspend fun loadCategories(id: Long): Boolean {
        val received = api.send<List<CategoryDto?>>(
            method = HttpMethod.GET,
            path = "/api/v1/stores/$id/categories",
            type = object : TypeToken<List<CategoryDto?>>() {}.type,
        ).getOrNull()?.data ?: return false
        if (id != loadedStore) return false
        categoryState.value = received.filterNotNull()
            .sortedBy { it.sortOrder ?: 0 }
            .mapNotNull { ServerCategory(it.categoryId ?: return@mapNotNull null, it.name ?: return@mapNotNull null) }
        return true
    }

    // ---- 품절 -----------------------------------------------------------------------------

    override suspend fun setMenuSoldOut(menuId: String, soldOut: Boolean, todayOnly: Boolean): Result<Unit> {
        val store = loadedStore
        val menu = find(menuId) ?: return missing()
        val body = if (todayOnly && soldOut) {
            mapOf("soldOut" to true, "todayOnly" to true)
        } else {
            mapOf("soldOut" to soldOut)
        }
        return patch("/api/v1/staff/stores/$store/menus/${menu.menuId}/sold-out", body).onSuccess {
            if (store == loadedStore) {
                publish(raw.map { if (it.menuId == menu.menuId) it.copy(soldOut = soldOut) else it })
            }
        }
    }

    override suspend fun setOptionSoldOut(optionId: String, menuName: String?, soldOut: Boolean): Result<Unit> {
        val store = loadedStore
        val targets = raw
            .filter { menuName == null || it.name == menuName }
            .flatMap { menu ->
                menu.groups.flatMap { group -> group.options.filter { optionId(group.name, it.name) == optionId } }
            }
        if (targets.isEmpty()) return missing()
        for (target in targets.filter { it.soldOut != soldOut }) {
            // 하나씩 보내고 성공한 것부터 반영한다. 중간에 실패하면 "일부 품절"로 남는다.
            val result = patch(
                "/api/v1/staff/stores/$store/option-items/${target.itemId}/sold-out",
                mapOf("soldOut" to soldOut),
            )
            if (result.isFailure) return result
            if (store != loadedStore) return missing()
            publish(
                raw.map { menu ->
                    menu.copy(
                        groups = menu.groups.map { group ->
                            group.copy(
                                options = group.options.map {
                                    if (it.itemId == target.itemId) it.copy(soldOut = soldOut) else it
                                },
                            )
                        },
                    )
                },
            )
        }
        return Result.success(Unit)
    }

    private suspend fun patch(path: String, body: Map<String, Boolean>): Result<Unit> {
        val result = api.send<Unit>(method = HttpMethod.PATCH, path = path, type = Unit::class.java, body = body)
        if (result.isSuccess) changes += 1
        return result.map { }
    }

    private fun missing(): Result<Unit> = Result.failure(IllegalStateException("목록에 없는 항목"))

    // ---- 추가 · 수정 · 삭제 ----------------------------------------------------------------

    override suspend fun saveMenu(menuId: String?, item: MenuItem): MenuEdit {
        val store = loadedStore ?: return MenuEdit.Failed
        val headers = proofHeader() ?: return MenuEdit.PinRequired
        val current = menuId?.let { find(it) ?: return MenuEdit.Failed }
        // 키를 모르는 사진을 보내면 서버의 사진이 지워진다.
        val imageKey = item.photo?.let { imageKeys[it] ?: return MenuEdit.Failed }
        val linked = current?.groups?.map { it.name }?.distinct().orEmpty()
        val groups = if (item.optionGroups == linked) {
            null
        } else {
            item.optionGroups.map { definition(current, it) ?: return MenuEdit.Failed }
        }
        val request = MenuRequest(
            name = item.name,
            price = item.price,
            description = item.description.ifBlank { null },
            categoryId = item.categoryIds.firstOrNull()?.takeIf { it != current?.categoryIds?.firstOrNull() },
            imageKey = imageKey,
            visible = !item.hidden,
            optionGroups = groups,
        )
        val path = "/api/v1/staff/stores/$store/menus"
        val result = api.send<MenuDto>(
            method = if (current == null) HttpMethod.POST else HttpMethod.PUT,
            path = if (current == null) path else "$path/${current.menuId}",
            type = MenuDto::class.java,
            body = request,
            headers = headers,
        )
        return result.fold({ applied(store, it.data.toMenu()) }, ::refusal)
    }

    override suspend fun deleteMenu(menuId: String): MenuEdit {
        val store = loadedStore ?: return MenuEdit.Failed
        val headers = proofHeader() ?: return MenuEdit.PinRequired
        val menu = find(menuId) ?: return MenuEdit.Failed
        val result = api.send<Unit>(
            method = HttpMethod.DELETE,
            path = "/api/v1/staff/stores/$store/menus/${menu.menuId}",
            type = Unit::class.java,
            headers = headers,
        )
        return result.fold(
            {
                if (store == loadedStore) {
                    changes += 1
                    removedAt[menu.menuId] = raw.indexOfFirst { it.menuId == menu.menuId }.coerceAtLeast(0)
                    publish(raw.filterNot { it.menuId == menu.menuId })
                }
                MenuEdit.Done
            },
            ::refusal,
        )
    }

    override suspend fun restoreMenu(menuId: String): MenuEdit {
        val store = loadedStore ?: return MenuEdit.Failed
        val headers = proofHeader() ?: return MenuEdit.PinRequired
        val id = menuId.toLongOrNull() ?: return MenuEdit.Failed
        val result = api.send<MenuDto>(
            method = HttpMethod.POST,
            path = "/api/v1/staff/stores/$store/menus/$id/restore",
            type = MenuDto::class.java,
            headers = headers,
        )
        return result.fold({ applied(store, it.data.toMenu(), removedAt.remove(id)) }, ::refusal)
    }

    override suspend fun addOptionGroup(group: OptionGroup, menuIds: List<String>): MenuEdit {
        val store = loadedStore ?: return MenuEdit.Failed
        if (menuIds.isEmpty()) {
            // 서버의 옵션은 메뉴에 딸려 있어 연결할 메뉴가 없으면 보낼 곳이 없다.
            drafts = drafts.filterNot { it.name == group.name } + group
            publish(raw)
            return MenuEdit.Kept
        }
        val headers = proofHeader() ?: return MenuEdit.PinRequired
        val targets = menuIds.map { find(it)?.menuId ?: return MenuEdit.Failed }
        val result = api.send<Unit>(
            method = HttpMethod.POST,
            path = "/api/v1/staff/stores/$store/option-groups",
            type = Unit::class.java,
            body = NewGroupRequest(group.toRequest(), targets),
            headers = headers,
        )
        result.exceptionOrNull()?.let { return refusal(it) }
        if (store != loadedStore) return MenuEdit.Done
        changes += 1
        // 다시 받기에 실패해도 연결이 보이게 먼저 넣는다. 옵션 번호는 다시 받아야 안다.
        val added = ServerGroup(
            name = group.name,
            required = group.required,
            maxSelect = 1,
            options = group.options.map { ServerOption(0L, it.name, soldOut = false, priceDelta = it.extraPrice) },
        )
        publish(raw.map { if (it.menuId in targets) it.copy(groups = it.groups + added) else it })
        load()
        return MenuEdit.Done
    }

    override suspend fun uploadPhoto(jpeg: ByteArray): Result<String> {
        val store = loadedStore ?: return Result.failure(IllegalStateException("로그인한 매장이 없다"))
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", "menu.jpg", jpeg.toRequestBody("image/jpeg".toMediaType()))
            .build()
        return api.send<UploadDto>(
            method = HttpMethod.POST,
            path = "/api/v1/staff/stores/$store/menu-images",
            type = UploadDto::class.java,
            content = body,
        ).mapCatching { response ->
            val key = response.data.imageKey ?: error("사진 키가 없다")
            val photo = response.data.imageUrl ?: key
            imageKeys[photo] = key
            photo
        }
    }

    private fun find(menuId: String): ServerMenu? = raw.firstOrNull { it.menuId.toString() == menuId }

    /** [current]에 이미 있는 구성, 연결 전인 새 그룹, 다른 메뉴가 가장 많이 쓰는 구성의 순서로 찾는다. */
    private fun definition(current: ServerMenu?, name: String): GroupRequest? =
        current?.groups?.firstOrNull { it.name == name }?.toRequest()
            ?: drafts.firstOrNull { it.name == name }?.toRequest()
            ?: raw.flatMap { menu -> menu.groups.filter { it.name == name } }
                .map { it.toRequest() }
                .takeIf { it.isNotEmpty() }
                ?.mostCommon()

    private fun proofHeader(): Map<String, String>? = proof()?.let { mapOf(PROOF_HEADER to it) }

    /** 서버가 돌려준 메뉴를 목록에 반영한다. @param index 되돌릴 때 원래 자리 */
    private suspend fun applied(store: Long, menu: ServerMenu?, index: Int? = null): MenuEdit {
        if (store != loadedStore) return MenuEdit.Done
        changes += 1
        if (menu == null) {
            load()
        } else if (raw.any { it.menuId == menu.menuId }) {
            publish(raw.map { if (it.menuId == menu.menuId) menu else it })
        } else {
            publish(raw.toMutableList().apply { add((index ?: size).coerceIn(0, size), menu) })
        }
        return MenuEdit.Done
    }

    private fun refusal(error: Throwable): MenuEdit {
        val rejected = error as? ApiException.Rejected ?: return MenuEdit.Failed
        return when {
            rejected.code == ApiCode.PIN_PROOF_INVALID -> MenuEdit.PinRequired
            rejected.code in EXPLAINED && rejected.serverMessage.isNotBlank() ->
                MenuEdit.Rejected(rejected.serverMessage)
            else -> MenuEdit.Failed
        }
    }

    // ---- 화면 값 ---------------------------------------------------------------------------

    private fun publish(menus: List<ServerMenu>) {
        raw = menus
        val priced = editableState.value
        // 서버에 생긴 이름은 임시로 둘 필요가 없다.
        val names = menus.flatMap { menu -> menu.groups.map { it.name } }.toSet()
        drafts = drafts.filterNot { it.name in names }
        menus.forEach { menu -> menu.photo?.let { imageKeys[it] = menu.imageKey!! } }

        menuState.value = menus.map { menu ->
            MenuItem(
                name = menu.name,
                price = menu.price,
                // 서버 메뉴의 분류는 categoryIds다.
                category = MenuCategory.COFFEE,
                soldOut = menu.soldOut,
                description = menu.description,
                optionGroups = menu.groups.map { it.name }.distinct(),
                hidden = menu.hidden,
                photo = menu.photo,
                serverId = menu.menuId,
                categoryIds = menu.categoryIds,
                ownOptionGroups = if (priced) menu.groups.map { it.toOptionGroup() } else emptyList(),
            )
        }
        groupState.value = menus
            .flatMap { menu -> menu.groups.map { menu.name to it } }
            .groupBy { (_, group) -> group.name }
            .map { (groupName, uses) -> merged(groupName, uses, priced) } +
            drafts.map { draft ->
                draft.copy(options = draft.options.map { it.copy(menus = emptyList(), key = optionId(draft.name, it.name)) })
            }
    }

    private fun ServerGroup.toOptionGroup() = OptionGroup(
        name = name,
        required = required,
        options = options.map { MenuOption(it.name, it.priceDelta, key = optionId(name, it.name)) },
        maxCount = maxSelect.takeIf { it > 1 },
    )

    /** 여러 메뉴의 같은 이름 그룹을 하나로 보여준다. */
    private fun merged(groupName: String, uses: List<Pair<String, ServerGroup>>, priced: Boolean): OptionGroup =
        OptionGroup(
            name = groupName,
            required = priced && uses.map { it.second.required }.mostCommon(),
            maxCount = uses.map { it.second.maxSelect }.mostCommon().takeIf { priced && it > 1 },
            options = uses
                .flatMap { (menu, group) -> group.options.map { menu to it } }
                .groupBy { (_, option) -> option.name }
                .map { (optionName, same) ->
                    val soldOutMenus = same.filter { (_, option) -> option.soldOut }.map { it.first }.toSet()
                    val everywhere = same.all { (_, option) -> option.soldOut }
                    val prices = same.map { it.second.priceDelta }
                    MenuOption(
                        name = optionName,
                        extraPrice = if (priced) prices.mostCommon() else 0,
                        soldOut = everywhere,
                        soldOutMenus = if (everywhere) emptySet() else soldOutMenus,
                        menus = same.map { it.first }.distinct(),
                        key = optionId(groupName, optionName),
                        priceVaries = priced && prices.distinct().size > 1,
                    )
                },
            partial = !priced,
        )

    private companion object {
        const val PROOF_HEADER = "X-Store-Pin-Proof"

        /** 서버의 문구를 그대로 보여줄 오류: 입력값, 마감 아님, 같은 이름의 메뉴 · 옵션 */
        val EXPLAINED = setOf(ApiCode.INVALID_INPUT, "MN001", "MN002", "MN003")
    }
}
