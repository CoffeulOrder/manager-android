package com.ormo.manager.domain

/** 메뉴 카테고리. 선언 순서가 칩 표시 순서다. */
enum class MenuCategory { COFFEE, DESSERT, ADE, SMOOTHIE, DRINK }

/** 서버의 메뉴 분류 */
data class ServerCategory(val id: Long, val name: String)

/** 옵션 하나. 서버 id가 없어 이름이 곧 식별자라 그룹이 달라도 겹치지 않는다. */
data class MenuOption(
    val name: String,
    /** 추가 금액(원) */
    val extraPrice: Int,
    /** 모든 메뉴에서 품절 */
    val soldOut: Boolean = false,
    /** 전체 품절이 아닐 때, 이 옵션만 품절인 메뉴 이름 */
    val soldOutMenus: Set<String> = emptySet(),
    /** 이 옵션을 쓰는 메뉴 이름. null이면 그룹을 연결한 메뉴 전부 */
    val menus: List<String>? = null,
    /** 서버 옵션의 식별자. null이면 이름이 곧 식별자다. */
    val key: String? = null,
    /** 추가 금액이 메뉴마다 다르다. [extraPrice]는 가장 많은 값이다. */
    val priceVaries: Boolean = false,
) {
    val id: String get() = key ?: name
}

data class OptionGroup(
    val name: String,
    val required: Boolean,
    val options: List<MenuOption>,
    /** 고를 수 있는 최대 개수. null이면 표시하지 않는다. */
    val maxCount: Int? = null,
    /** 옛 서버에서 받은 그룹. 필수 여부와 추가 금액을 몰라 보이지 않는다. */
    val partial: Boolean = false,
)

data class MenuItem(
    /** 메뉴 이름. 서버 id가 생기기 전까지 이름이 곧 식별자다. */
    val name: String,
    /** 기본 가격(원). 옵션 추가금은 주문에만 반영된다. */
    val price: Int,
    val category: MenuCategory,
    val soldOut: Boolean = false,
    /** 고객 앱 메뉴에 보일 설명 */
    val description: String = "",
    /** 연결한 옵션 그룹 이름. 고객 앱 옵션 선택에 이 순서대로 보인다. */
    val optionGroups: List<String> = emptyList(),
    /** 고객 앱에서 숨긴 메뉴. 품절(오늘만)과 달리 오래 팔지 않을 때 쓴다. */
    val hidden: Boolean = false,
    /** 메뉴 사진(선택). 지금은 앱 캐시의 파일 경로, 서버를 붙이면 서버가 주는 값 */
    val photo: String? = null,
    /** 서버의 메뉴 번호. 있으면 서버 메뉴이며 분류는 [category]가 아니라 [categoryIds]다. */
    val serverId: Long? = null,
    /** 서버의 분류 번호 */
    val categoryIds: List<Long> = emptyList(),
    /** 서버가 이 메뉴에 저장한 옵션 그룹. 추가금은 메뉴마다 다를 수 있다. */
    val ownOptionGroups: List<OptionGroup> = emptyList(),
) {
    /** 목록에서 메뉴를 가리키는 값 */
    val id: String get() = serverId?.toString() ?: name
}

/** 이 옵션 그룹을 쓰는 메뉴 수 */
fun List<MenuItem>.countUsing(groupName: String): Int = count { groupName in it.optionGroups }

/** [original](고치는 중인 메뉴, 새 메뉴면 null)이 아닌 다른 메뉴가 같은 이름을 쓰는지 */
fun List<MenuItem>.isNameTaken(name: String, original: String?): Boolean =
    any { it.name == name && it.name != original }

/** 이름과 가격이 있고 이름이 겹치지 않아야 저장한다. */
fun List<MenuItem>.canSave(original: String?, item: MenuItem): Boolean =
    item.name.isNotBlank() && item.price > 0 && !isNameTaken(item.name, original)

/** 그룹 이름이나 항목 이름이 이미 있거나 새 그룹 안에서 겹치는지 */
fun List<OptionGroup>.hasDuplicateName(groupName: String, optionNames: List<String>): Boolean {
    val used = flatMap { group -> group.options.map { it.name } }.toSet()
    return any { it.name == groupName } ||
        optionNames.any { it in used } ||
        optionNames.size != optionNames.toSet().size
}

fun List<OptionGroup>.canAdd(group: OptionGroup): Boolean {
    val names = group.options.map { it.name }
    return group.name.isNotBlank() &&
        names.isNotEmpty() &&
        names.none { it.isBlank() } &&
        !hasDuplicateName(group.name, names)
}
