package com.ormo.manager.data

import com.google.gson.reflect.TypeToken
import com.ormo.manager.domain.MenuCategory
import com.ormo.manager.domain.MenuItem
import com.ormo.manager.domain.MenuOption
import com.ormo.manager.domain.OptionGroup
import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.HttpMethod
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class MenuLoad { LOADING, LOADED, FAILED }

/** 서버의 메뉴 목록과 품절. 메뉴 추가 · 수정은 서버에 없다. */
interface MenuGateway {
    val menus: StateFlow<List<MenuItem>>
    val optionGroups: StateFlow<List<OptionGroup>>

    /** 한 번이라도 받았으면 [MenuLoad.LOADED]이고, 그 뒤의 실패는 받은 목록을 그대로 둔다. */
    val state: StateFlow<MenuLoad>

    suspend fun load(): Boolean

    /** @param menuId [com.ormo.manager.domain.MenuItem.id] */
    suspend fun setMenuSoldOut(menuId: String, soldOut: Boolean): Result<Unit>

    /**
     * @param optionId [com.ormo.manager.domain.MenuOption.id]
     * @param menuName null이면 그 옵션을 쓰는 모든 메뉴
     */
    suspend fun setOptionSoldOut(optionId: String, menuName: String?, soldOut: Boolean): Result<Unit>
}

/** MS-12 응답의 항목 */
private data class MenuDto(
    val menuId: Long?,
    val name: String?,
    val status: String?,
    val soldOut: Boolean?,
    val optionGroups: List<GroupDto?>?,
)

private data class GroupDto(val name: String?, val options: List<OptionDto?>?)

private data class OptionDto(val optionItemId: Long?, val name: String?, val soldOut: Boolean?)

private data class ServerOption(val itemId: Long, val group: String, val name: String, val soldOut: Boolean) {
    val id get() = "$group/$name"
}

private data class ServerMenu(
    val menuId: Long,
    val name: String,
    val hidden: Boolean,
    val soldOut: Boolean,
    val options: List<ServerOption>,
)

private fun MenuDto.toMenu(): ServerMenu? {
    return ServerMenu(
        menuId = menuId ?: return null,
        name = name ?: return null,
        hidden = status != "ACTIVE",
        soldOut = soldOut == true,
        options = optionGroups.orEmpty().filterNotNull().flatMap { group ->
            val groupName = group.name ?: return@flatMap emptyList()
            group.options.orEmpty().filterNotNull().mapNotNull { option ->
                ServerOption(
                    itemId = option.optionItemId ?: return@mapNotNull null,
                    group = groupName,
                    name = option.name ?: return@mapNotNull null,
                    soldOut = option.soldOut == true,
                )
            }
        },
    )
}

/**
 * 직원용 메뉴 목록과 품절 변경(MS-12 · 13 · 14, 새 서버만).
 *
 * 서버가 주지 않는 것: 가격, 카테고리, 설명, 사진(B18), 옵션 그룹의 필수 여부. 화면은 그 자리를 비운다.
 * 서버의 옵션은 메뉴마다 따로 있어, 그룹 이름과 옵션 이름이 같으면 한 옵션으로 묶어 보여주고
 * 바꿀 때는 메뉴마다 보낸다.
 *
 * 메인 스레드에서만 부른다.
 *
 * @param storeId 로그인한 매장. 로그인하지 않았으면 null
 */
class ServerMenuRepository(
    private val api: ApiClient,
    private val storeId: () -> Long?,
) : MenuGateway {

    private var raw: List<ServerMenu> = emptyList()
    private var loadedStore: Long? = null

    /** 품절을 바꾼 횟수. 그 전에 물어본 목록은 늦게 와도 버린다. */
    private var changes = 0

    private val menuState = MutableStateFlow<List<MenuItem>>(emptyList())
    private val groupState = MutableStateFlow<List<OptionGroup>>(emptyList())
    private val loadState = MutableStateFlow(MenuLoad.LOADING)

    override val menus: StateFlow<List<MenuItem>> = menuState.asStateFlow()
    override val optionGroups: StateFlow<List<OptionGroup>> = groupState.asStateFlow()
    override val state: StateFlow<MenuLoad> = loadState.asStateFlow()

    override suspend fun load(): Boolean {
        val id = storeId() ?: return false
        if (id != loadedStore) {
            loadedStore = id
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
        if (before == changes) publish(received.mapNotNull { it?.toMenu() })
        loadState.value = MenuLoad.LOADED
        return true
    }

    override suspend fun setMenuSoldOut(menuId: String, soldOut: Boolean): Result<Unit> {
        val store = loadedStore
        val menu = raw.firstOrNull { it.menuId.toString() == menuId } ?: return missing()
        return patch("/api/v1/staff/stores/$store/menus/${menu.menuId}/sold-out", soldOut).onSuccess {
            if (store == loadedStore) {
                publish(raw.map { if (it.menuId == menu.menuId) it.copy(soldOut = soldOut) else it })
            }
        }
    }

    override suspend fun setOptionSoldOut(optionId: String, menuName: String?, soldOut: Boolean): Result<Unit> {
        val store = loadedStore
        val targets = raw
            .filter { menuName == null || it.name == menuName }
            .flatMap { menu -> menu.options.filter { it.id == optionId } }
        if (targets.isEmpty()) return missing()
        for (target in targets.filter { it.soldOut != soldOut }) {
            // 하나씩 보내고 성공한 것부터 반영한다. 중간에 실패하면 "일부 품절"로 남는다.
            val result = patch("/api/v1/staff/stores/$store/option-items/${target.itemId}/sold-out", soldOut)
            if (result.isFailure) return result
            if (store != loadedStore) return missing()
            publish(
                raw.map { menu ->
                    menu.copy(
                        options = menu.options.map {
                            if (it.itemId == target.itemId) it.copy(soldOut = soldOut) else it
                        },
                    )
                },
            )
        }
        return Result.success(Unit)
    }

    private suspend fun patch(path: String, soldOut: Boolean): Result<Unit> {
        val result = api.send<Unit>(
            method = HttpMethod.PATCH,
            path = path,
            type = Unit::class.java,
            body = mapOf("soldOut" to soldOut),
        )
        if (result.isSuccess) changes += 1
        return result.map { }
    }

    private fun missing(): Result<Unit> = Result.failure(IllegalStateException("목록에 없는 항목"))

    private fun publish(menus: List<ServerMenu>) {
        raw = menus
        menuState.value = menus.map { menu ->
            MenuItem(
                name = menu.name,
                // 서버가 주지 않는다. 화면은 서버 메뉴의 가격 · 카테고리를 보이지 않는다.
                price = 0,
                category = MenuCategory.COFFEE,
                soldOut = menu.soldOut,
                optionGroups = menu.options.map { it.group }.distinct(),
                hidden = menu.hidden,
                serverId = menu.menuId,
            )
        }
        groupState.value = menus
            .flatMap { menu -> menu.options.map { menu.name to it } }
            .groupBy { (_, option) -> option.group }
            .map { (groupName, uses) ->
                OptionGroup(
                    name = groupName,
                    required = false,
                    options = uses.groupBy { (_, option) -> option.name }.map { (optionName, same) ->
                        val soldOutMenus = same.filter { (_, option) -> option.soldOut }.map { it.first }.toSet()
                        val everywhere = same.all { (_, option) -> option.soldOut }
                        MenuOption(
                            name = optionName,
                            extraPrice = 0,
                            soldOut = everywhere,
                            soldOutMenus = if (everywhere) emptySet() else soldOutMenus,
                            menus = same.map { it.first }.distinct(),
                            key = "$groupName/$optionName",
                        )
                    },
                    partial = true,
                )
            }
    }
}
