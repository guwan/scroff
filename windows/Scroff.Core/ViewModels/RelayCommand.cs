using System;
using System.Windows.Input;

namespace Scroff.ViewModels;

/// <summary>
/// 极简 ICommand 实现（手写 MVVM，不依赖 CommunityToolkit，保证 net8 / net48 离线均可构建）。
/// CanExecuteChanged 挂到 CommandManager.RequerySuggested，由 WPF 在交互时自动重算可用性。
/// </summary>
public class RelayCommand : ICommand
{
    private readonly Action<object?> _execute;
    private readonly Predicate<object?>? _canExecute;

    public RelayCommand(Action<object?> execute, Predicate<object?>? canExecute = null)
    {
        _execute = execute ?? throw new ArgumentNullException(nameof(execute));
        _canExecute = canExecute;
    }

    public bool CanExecute(object? parameter) => _canExecute == null || _canExecute(parameter);

    public void Execute(object? parameter) => _execute(parameter);

    public event EventHandler? CanExecuteChanged
    {
        add => CommandManager.RequerySuggested += value;
        remove => CommandManager.RequerySuggested -= value;
    }
}
