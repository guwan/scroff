#if NETFRAMEWORK
// net48 缺少 IsExternalInit 编译期类型，init 访问器（更新模块的模型属性）依赖它。
// net8 内置该类型，此文件在 net8 下不参与编译。
namespace System.Runtime.CompilerServices;

internal static class IsExternalInit
{
}
#endif
